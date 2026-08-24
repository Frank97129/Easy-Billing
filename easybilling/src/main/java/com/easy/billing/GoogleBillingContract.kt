package com.easy.billing

/** Supplies the currently signed-in account. Return null while signed out. */
fun interface BillingAccountProvider {
    fun currentAccountId(): String?
}

/**
 * Verifies and fulfils a purchase on the application's backend.
 *
 * Return [PurchaseVerificationResult.Verified] only after the backend has
 * durably recorded the token and granted the entitlement exactly once.
 */
fun interface GooglePurchaseVerifier {
    suspend fun verify(purchase: GooglePurchase): PurchaseVerificationResult
}

data class GooglePurchase(
    val productId: String,
    val purchaseToken: String,
    val businessOrderId: String,
    val accountId: String,
    val googleOrderId: String?,
    val purchaseTimeMillis: Long,
    val quantity: Int,
    val originalJson: String,
    val signature: String
)

sealed interface PurchaseVerificationResult {
    /** The backend verified and fulfilled the purchase; it may now be consumed. */
    data object Verified : PurchaseVerificationResult

    /** Verification is temporarily unavailable and should be retried. */
    data object RetryableFailure : PurchaseVerificationResult

    /** The purchase is still pending and must not be consumed. */
    data object Pending : PurchaseVerificationResult

    /** Verification permanently rejected the purchase. */
    data object Rejected : PurchaseVerificationResult
}

data class GoogleBillingConfig(
    val enabled: Boolean = true,
    val observeApplicationLifecycle: Boolean = true,
    val verificationAttempts: Int = 3,
    val consumeAttempts: Int = 3,
    val retryBaseDelayMillis: Long = 1_000L,
    val restoreDebounceMillis: Long = 1_000L
) {
    init {
        require(verificationAttempts > 0) { "verificationAttempts must be positive" }
        require(consumeAttempts > 0) { "consumeAttempts must be positive" }
        require(retryBaseDelayMillis >= 0L) { "retryBaseDelayMillis cannot be negative" }
        require(restoreDebounceMillis >= 0L) { "restoreDebounceMillis cannot be negative" }
    }
}

data class GoogleBillingProduct(
    val productId: String,
    val title: String,
    val description: String,
    val formattedPrice: String,
    val priceAmountMicros: Long,
    val priceCurrencyCode: String
)

sealed interface QueryProductsResult {
    data class Success(val products: List<GoogleBillingProduct>) : QueryProductsResult
    data class Failed(val responseCode: Int, val debugMessage: String) : QueryProductsResult
    data object Disabled : QueryProductsResult
    data object NotInitialized : QueryProductsResult
}

sealed interface LaunchResult {
    data object Started : LaunchResult
    data object Disabled : LaunchResult
    data object NotInitialized : LaunchResult
    data object ProductNotFound : LaunchResult
    data class InvalidArgument(val message: String) : LaunchResult
    data class Failed(val responseCode: Int, val debugMessage: String) : LaunchResult
}

sealed interface GoogleBillingEvent {
    data class PurchasePending(val productIds: List<String>) : GoogleBillingEvent

    data class PurchaseCompleted(
        val productId: String,
        val businessOrderId: String
    ) : GoogleBillingEvent

    data class PurchaseRejected(
        val productId: String,
        val businessOrderId: String?
    ) : GoogleBillingEvent

    data class Error(
        val operation: Operation,
        val responseCode: Int,
        val debugMessage: String
    ) : GoogleBillingEvent

    enum class Operation {
        Connect,
        QueryProducts,
        QueryPurchases,
        LaunchPurchase,
        VerifyPurchase,
        ConsumePurchase
    }
}
