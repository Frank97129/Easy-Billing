package com.easy.billing

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Application-scoped owner of the Google Play Billing connection.
 *
 * This class supports consumable one-time products. It verifies each purchase
 * through [GooglePurchaseVerifier] before consuming it. Call [release] only
 * when this manager will never be used again.
 */
class ApexGoogleBillingManager(
    context: Context,
    private val accountProvider: BillingAccountProvider,
    private val purchaseVerifier: GooglePurchaseVerifier,
    private val config: GoogleBillingConfig = GoogleBillingConfig()
) : PurchasesUpdatedListener {

    private val applicationContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectionMutex = Mutex()
    private val restoreMutex = Mutex()
    private val processingTokens = ConcurrentHashMap.newKeySet<String>()
    private val productCache = ConcurrentHashMap<String, ProductDetails>()
    private val started = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val lifecycleObserverAttached = AtomicBoolean(false)
    private val _events = MutableSharedFlow<GoogleBillingEvent>(extraBufferCapacity = 32)
    private val mainHandler = Handler(Looper.getMainLooper())

    val events: SharedFlow<GoogleBillingEvent> = _events.asSharedFlow()

    @Volatile
    private var billingClient: BillingClient? = null

    private var lastRestoreElapsedTime: Long? = null

    private val processObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            refreshOwnedPurchases()
        }
    }

    /** Initializes the client and restores unconsumed purchases in the background. */
    fun start() {
        if (!config.enabled || released.get()) return
        if (!started.compareAndSet(false, true)) return

        val client = runCatching {
            BillingClient.newBuilder(applicationContext)
                .setListener(this)
                .enablePendingPurchases(
                    PendingPurchasesParams.newBuilder()
                        .enableOneTimeProducts()
                        .build()
                )
                .enableAutoServiceReconnection()
                .build()
        }.getOrElse {
            started.set(false)
            _events.tryEmit(
                GoogleBillingEvent.Error(
                    GoogleBillingEvent.Operation.Connect,
                    BillingClient.BillingResponseCode.ERROR,
                    it.message.orEmpty()
                )
            )
            return
        }

        billingClient = client
        if (config.observeApplicationLifecycle) {
            attachProcessObserver()
        }
        scope.launch { restoreOwnedPurchasesInternal(force = true) }
    }

    /** Connects if necessary and queries all unconsumed one-time purchases. */
    fun refreshOwnedPurchases() {
        if (!config.enabled || released.get()) return
        if (accountProvider.currentAccountId().isNullOrBlank()) return
        start()
        scope.launch { restoreOwnedPurchasesInternal(force = false) }
    }

    suspend fun queryProducts(productIds: Collection<String>): QueryProductsResult {
        if (!config.enabled) return QueryProductsResult.Disabled
        if (released.get()) return QueryProductsResult.NotInitialized
        val ids = productIds.map(String::trim).filter(String::isNotEmpty).distinct()
        if (ids.isEmpty()) return QueryProductsResult.Success(emptyList())

        start()
        val client = billingClient ?: return QueryProductsResult.NotInitialized
        val connection = runCatching { ensureConnected(client) }
            .getOrElse {
                return QueryProductsResult.Failed(
                    BillingClient.BillingResponseCode.ERROR,
                    it.message.orEmpty()
                )
            }
        if (!connection.isOk()) return connection.toQueryFailure()

        val result = runCatching { queryProductDetails(client, ids) }
            .getOrElse {
                return QueryProductsResult.Failed(
                    BillingClient.BillingResponseCode.ERROR,
                    it.message.orEmpty()
                )
            }
        if (!result.billingResult.isOk()) return result.billingResult.toQueryFailure()

        result.productDetails.forEach { productCache[it.productId] = it }
        return QueryProductsResult.Success(result.productDetails.mapNotNull(::toBillingProduct))
    }

    suspend fun launchPurchase(
        activity: Activity,
        productId: String,
        businessOrderId: String,
        offerId: String? = null
    ): LaunchResult {
        val accountId = accountProvider.currentAccountId()
            ?: return LaunchResult.InvalidArgument("No signed-in account")
        return launchPurchase(activity, productId, businessOrderId, accountId, offerId)
    }

    suspend fun launchPurchase(
        activity: Activity,
        productId: String,
        businessOrderId: String,
        accountId: String,
        offerId: String? = null
    ): LaunchResult {
        if (!config.enabled) return LaunchResult.Disabled
        if (released.get()) return LaunchResult.NotInitialized

        val normalizedProductId = productId.trim()
        val normalizedOrderId = businessOrderId.trim()
        val normalizedAccountId = accountId.trim()
        validateIdentifier("productId", normalizedProductId)?.let { return it }
        validateObfuscatedIdentifier("businessOrderId", normalizedOrderId)?.let { return it }
        validateObfuscatedIdentifier("accountId", normalizedAccountId)?.let { return it }
        if (accountProvider.currentAccountId()?.trim() != normalizedAccountId) {
            return LaunchResult.InvalidArgument("accountId is not the current signed-in account")
        }

        start()
        val client = billingClient ?: return LaunchResult.NotInitialized
        val connection = runCatching { ensureConnected(client) }
            .getOrElse { return billingExceptionFailure(it) }
        if (!connection.isOk()) return connection.toLaunchFailure()

        val details = productCache[normalizedProductId] ?: run {
            val query = runCatching {
                queryProductDetails(client, listOf(normalizedProductId))
            }.getOrElse { return billingExceptionFailure(it) }
            if (!query.billingResult.isOk()) return query.billingResult.toLaunchFailure()
            query.productDetails.firstOrNull()?.also {
                productCache[it.productId] = it
            } ?: return LaunchResult.ProductNotFound
        }

        val productParams = createProductParams(details, offerId)
            ?: return LaunchResult.ProductNotFound
        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
            .setObfuscatedAccountId(normalizedAccountId)
            .setObfuscatedProfileId(normalizedOrderId)
            .build()

        val result = withContext(Dispatchers.Main.immediate) {
            if (activity.isFinishing || activity.isDestroyed) {
                return@withContext BillingResult.newBuilder()
                    .setResponseCode(BillingClient.BillingResponseCode.ERROR)
                    .setDebugMessage("Activity is not available")
                    .build()
            }
            client.launchBillingFlow(activity, flowParams)
        }

        if (result.responseCode == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
            refreshOwnedPurchases()
        }
        if (!result.isOk()) {
            _events.tryEmit(result.toEvent(GoogleBillingEvent.Operation.LaunchPurchase))
        }
        return if (result.isOk()) LaunchResult.Started else result.toLaunchFailure()
    }

    override fun onPurchasesUpdated(
        billingResult: BillingResult,
        purchases: List<Purchase>?
    ) {
        when (billingResult.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                scope.launch { processPurchases(purchases.orEmpty()) }
            }

            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                refreshOwnedPurchases()
            }

            BillingClient.BillingResponseCode.USER_CANCELED -> Unit
            else -> _events.tryEmit(
                billingResult.toEvent(GoogleBillingEvent.Operation.LaunchPurchase)
            )
        }
    }

    /** Releases the Billing client. This manager instance cannot be restarted. */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        if (config.observeApplicationLifecycle) {
            detachProcessObserver()
        }
        billingClient?.endConnection()
        billingClient = null
        productCache.clear()
        processingTokens.clear()
        scope.cancel()
    }

    private suspend fun restoreOwnedPurchasesInternal(force: Boolean) {
        restoreMutex.withLock {
            val accountId = accountProvider.currentAccountId()
                ?.takeIf(String::isNotBlank)
                ?: return@withLock
            val now = SystemClock.elapsedRealtime()
            val previousRestore = lastRestoreElapsedTime
            if (
                !force &&
                previousRestore != null &&
                now - previousRestore < config.restoreDebounceMillis
            ) {
                return@withLock
            }
            lastRestoreElapsedTime = now

            val client = billingClient ?: return@withLock
            val connection = runCatching { ensureConnected(client) }
                .getOrElse {
                    _events.tryEmit(
                        GoogleBillingEvent.Error(
                            GoogleBillingEvent.Operation.Connect,
                            BillingClient.BillingResponseCode.ERROR,
                            it.message.orEmpty()
                        )
                    )
                    return@withLock
                }
            if (!connection.isOk()) {
                _events.tryEmit(connection.toEvent(GoogleBillingEvent.Operation.Connect))
                return@withLock
            }
            queryOwnedPurchases(client, accountId)
        }
    }

    private suspend fun queryOwnedPurchases(client: BillingClient, accountId: String) {
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()
        val result = runCatching {
            suspendCancellableCoroutine<PurchasesQueryResult> { continuation ->
                client.queryPurchasesAsync(params) { billingResult, purchases ->
                    if (continuation.isActive) {
                        continuation.resume(PurchasesQueryResult(billingResult, purchases))
                    }
                }
            }
        }.getOrElse {
            _events.tryEmit(
                GoogleBillingEvent.Error(
                    GoogleBillingEvent.Operation.QueryPurchases,
                    BillingClient.BillingResponseCode.ERROR,
                    it.message.orEmpty()
                )
            )
            return
        }
        if (!result.billingResult.isOk()) {
            _events.tryEmit(
                result.billingResult.toEvent(GoogleBillingEvent.Operation.QueryPurchases)
            )
            return
        }
        processPurchases(result.purchases, accountId)
    }

    private suspend fun processPurchases(
        purchases: List<Purchase>,
        expectedAccountId: String? = accountProvider.currentAccountId()
    ) {
        purchases.forEach { purchase ->
            try {
                processPurchase(purchase, expectedAccountId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                _events.tryEmit(
                    GoogleBillingEvent.Error(
                        GoogleBillingEvent.Operation.VerifyPurchase,
                        BillingClient.BillingResponseCode.ERROR,
                        error.message.orEmpty()
                    )
                )
            }
        }
    }

    private suspend fun processPurchase(purchase: Purchase, expectedAccountId: String?) {
        if (purchase.purchaseState == Purchase.PurchaseState.PENDING) {
            _events.tryEmit(GoogleBillingEvent.PurchasePending(purchase.products))
            return
        }
        if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) return
        if (!belongsToAccount(purchase, expectedAccountId)) return
        if (!processingTokens.add(purchase.purchaseToken)) return

        try {
            val googlePurchase = purchase.toGooglePurchase() ?: return
            when (verifyWithRetry(googlePurchase)) {
                PurchaseVerificationResult.Verified -> {
                    if (consumePurchase(purchase)) {
                        _events.emit(
                            GoogleBillingEvent.PurchaseCompleted(
                                googlePurchase.productId,
                                googlePurchase.businessOrderId
                            )
                        )
                    }
                }

                PurchaseVerificationResult.Pending -> {
                    _events.emit(GoogleBillingEvent.PurchasePending(purchase.products))
                }

                PurchaseVerificationResult.Rejected -> {
                    _events.emit(
                        GoogleBillingEvent.PurchaseRejected(
                            googlePurchase.productId,
                            googlePurchase.businessOrderId
                        )
                    )
                }

                PurchaseVerificationResult.RetryableFailure -> {
                    _events.emit(
                        GoogleBillingEvent.Error(
                            GoogleBillingEvent.Operation.VerifyPurchase,
                            BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                            "Purchase verification is temporarily unavailable"
                        )
                    )
                }
            }
        } finally {
            processingTokens.remove(purchase.purchaseToken)
        }
    }

    private suspend fun verifyWithRetry(
        purchase: GooglePurchase
    ): PurchaseVerificationResult {
        repeat(config.verificationAttempts) { attempt ->
            val result = try {
                purchaseVerifier.verify(purchase)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                PurchaseVerificationResult.RetryableFailure
            }
            if (result != PurchaseVerificationResult.RetryableFailure) return result
            if (attempt < config.verificationAttempts - 1) delayForAttempt(attempt)
        }
        return PurchaseVerificationResult.RetryableFailure
    }

    private suspend fun consumePurchase(purchase: Purchase): Boolean {
        val client = billingClient ?: return false
        val params = ConsumeParams.newBuilder()
            .setPurchaseToken(purchase.purchaseToken)
            .build()

        repeat(config.consumeAttempts) { attempt ->
            val connection = runCatching { ensureConnected(client) }.getOrNull()
            if (connection?.isOk() == true) {
                val result = runCatching {
                    suspendCancellableCoroutine<BillingResult> { continuation ->
                        client.consumeAsync(params) { billingResult, _ ->
                            if (continuation.isActive) continuation.resume(billingResult)
                        }
                    }
                }.getOrNull()
                if (result?.isOk() == true) return true
                result?.let {
                    _events.tryEmit(
                        it.toEvent(GoogleBillingEvent.Operation.ConsumePurchase)
                    )
                }
            }
            if (attempt < config.consumeAttempts - 1) delayForAttempt(attempt)
        }
        return false
    }

    private fun Purchase.toGooglePurchase(): GooglePurchase? {
        val accountId = accountIdentifiers?.obfuscatedAccountId
            ?.takeIf(String::isNotBlank)
            ?: return null
        val businessOrderId = accountIdentifiers?.obfuscatedProfileId
            ?.takeIf(String::isNotBlank)
            ?: return null
        val productId = products.singleOrNull()
            ?.takeIf(String::isNotBlank)
            ?: return null
        return GooglePurchase(
            productId = productId,
            purchaseToken = purchaseToken,
            businessOrderId = businessOrderId,
            accountId = accountId,
            googleOrderId = orderId,
            purchaseTimeMillis = purchaseTime,
            quantity = quantity,
            originalJson = originalJson,
            signature = signature
        )
    }

    private fun belongsToAccount(purchase: Purchase, expectedAccountId: String?): Boolean {
        if (expectedAccountId.isNullOrBlank()) return false
        return purchase.accountIdentifiers?.obfuscatedAccountId == expectedAccountId
    }

    private fun createProductParams(
        productDetails: ProductDetails,
        offerId: String?
    ): BillingFlowParams.ProductDetailsParams? {
        val offers = productDetails.oneTimePurchaseOfferDetailsList.orEmpty()
        val offer = if (offerId.isNullOrBlank()) {
            offers.firstOrNull { it.offerId.isNullOrBlank() } ?: offers.firstOrNull()
        } else {
            offers.firstOrNull { it.offerId == offerId }
        } ?: return null

        val builder = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(productDetails)
        offer.offerToken
            ?.takeIf(String::isNotBlank)
            ?.let(builder::setOfferToken)
        return builder.build()
    }

    private suspend fun queryProductDetails(
        client: BillingClient,
        productIds: List<String>
    ): ProductDetailsQueryResult {
        val products = productIds.map { productId ->
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(productId)
                .setProductType(BillingClient.ProductType.INAPP)
                .build()
        }
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(products)
            .build()
        return suspendCancellableCoroutine { continuation ->
            client.queryProductDetailsAsync(params) { billingResult, queryResult ->
                if (continuation.isActive) {
                    continuation.resume(
                        ProductDetailsQueryResult(
                            billingResult,
                            queryResult.productDetailsList
                        )
                    )
                }
            }
        }
    }

    private fun toBillingProduct(details: ProductDetails): GoogleBillingProduct? {
        val offer = details.oneTimePurchaseOfferDetailsList.orEmpty()
            .firstOrNull { it.offerId.isNullOrBlank() }
            ?: details.oneTimePurchaseOfferDetailsList.orEmpty().firstOrNull()
            ?: return null
        return GoogleBillingProduct(
            productId = details.productId,
            title = details.title,
            description = details.description,
            formattedPrice = offer.formattedPrice,
            priceAmountMicros = offer.priceAmountMicros,
            priceCurrencyCode = offer.priceCurrencyCode
        )
    }

    private suspend fun ensureConnected(client: BillingClient): BillingResult {
        if (client.isReady) return okBillingResult()
        return connectionMutex.withLock {
            if (client.isReady) return@withLock okBillingResult()
            suspendCancellableCoroutine { continuation ->
                client.startConnection(object : BillingClientStateListener {
                    override fun onBillingSetupFinished(billingResult: BillingResult) {
                        if (continuation.isActive) continuation.resume(billingResult)
                    }

                    override fun onBillingServiceDisconnected() {
                        if (continuation.isActive) {
                            continuation.resume(
                                BillingResult.newBuilder()
                                    .setResponseCode(
                                        BillingClient.BillingResponseCode.SERVICE_DISCONNECTED
                                    )
                                    .setDebugMessage("Billing service disconnected during setup")
                                    .build()
                            )
                        }
                    }
                })
            }
        }
    }

    private fun attachProcessObserver() {
        mainHandler.post {
            if (released.get()) return@post
            if (lifecycleObserverAttached.compareAndSet(false, true)) {
                ProcessLifecycleOwner.get().lifecycle.addObserver(processObserver)
            }
        }
    }

    private fun detachProcessObserver() {
        mainHandler.post {
            if (lifecycleObserverAttached.compareAndSet(true, false)) {
                ProcessLifecycleOwner.get().lifecycle.removeObserver(processObserver)
            }
        }
    }

    private suspend fun delayForAttempt(attempt: Int) {
        delay(config.retryBaseDelayMillis * (1L shl attempt))
    }

    private fun validateIdentifier(name: String, value: String): LaunchResult.InvalidArgument? {
        return if (value.isBlank()) LaunchResult.InvalidArgument("$name cannot be blank") else null
    }

    private fun validateObfuscatedIdentifier(
        name: String,
        value: String
    ): LaunchResult.InvalidArgument? {
        if (value.isBlank()) return LaunchResult.InvalidArgument("$name cannot be blank")
        if (value.toByteArray(Charsets.UTF_8).size > MAX_OBFUSCATED_ID_BYTES) {
            return LaunchResult.InvalidArgument("$name cannot exceed 64 UTF-8 bytes")
        }
        return null
    }

    private fun BillingResult.isOk(): Boolean {
        return responseCode == BillingClient.BillingResponseCode.OK
    }

    private fun BillingResult.toLaunchFailure(): LaunchResult.Failed {
        return LaunchResult.Failed(responseCode, debugMessage)
    }

    private fun BillingResult.toQueryFailure(): QueryProductsResult.Failed {
        return QueryProductsResult.Failed(responseCode, debugMessage)
    }

    private fun BillingResult.toEvent(
        operation: GoogleBillingEvent.Operation
    ): GoogleBillingEvent.Error {
        return GoogleBillingEvent.Error(operation, responseCode, debugMessage)
    }

    private fun billingExceptionFailure(error: Throwable): LaunchResult.Failed {
        return LaunchResult.Failed(
            BillingClient.BillingResponseCode.ERROR,
            error.message.orEmpty()
        )
    }

    private fun okBillingResult(): BillingResult {
        return BillingResult.newBuilder()
            .setResponseCode(BillingClient.BillingResponseCode.OK)
            .build()
    }

    private data class ProductDetailsQueryResult(
        val billingResult: BillingResult,
        val productDetails: List<ProductDetails>
    )

    private data class PurchasesQueryResult(
        val billingResult: BillingResult,
        val purchases: List<Purchase>
    )

    private companion object {
        const val MAX_OBFUSCATED_ID_BYTES = 64
    }
}
