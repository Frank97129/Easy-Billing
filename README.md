# Easy Google Billing

Reusable Android library for consumable Google Play one-time products, based on
Google Play Billing Library 8.3.0.

The library owns:

- one application-scoped Billing connection;
- automatic service reconnection;
- product detail queries and Billing Flow launch;
- pending purchase handling;
- foreground and startup restoration via `queryPurchasesAsync`;
- duplicate-token protection;
- backend verification retries;
- consumption only after backend verification succeeds.

The host application owns:

- the signed-in account ID;
- business order creation;
- backend verification and idempotent fulfilment;
- UI and analytics.

## Dependency

As a source module:

```kotlin
implementation(project(":easybilling"))
```

Publish to Maven Local:

```shell
./gradlew :easybilling:publishReleasePublicationToMavenLocal
```

Then consume it from another project:

```kotlin
repositories {
    google()
    mavenCentral()
    mavenLocal()
}

dependencies {
    implementation("com.easy.billing:easy-google-billing:1.0.0")
}
```

## JitPack

After pushing a tag such as `1.0.0`, add JitPack to the consuming project:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

Then add the library module:

```kotlin
implementation("com.github.Frank97129.Easy-Billing:easy-google-billing:1.0.0")
```

A commit hash or `main-SNAPSHOT` can be used instead of a release tag while testing.

## Create The Manager

Create one manager for the whole application. Do not create one per Activity.

```kotlin
val billingManager = ApexGoogleBillingManager(
    context = application,
    accountProvider = BillingAccountProvider {
        session.currentUserId?.toString()
    },
    purchaseVerifier = GooglePurchaseVerifier { purchase ->
        val response = paymentApi.verifyGooglePlayPurchase(
            orderId = purchase.businessOrderId.toLong(),
            productId = purchase.productId,
            purchaseToken = purchase.purchaseToken
        )

        when {
            response.verified -> PurchaseVerificationResult.Verified
            response.purchaseState == "PENDING" -> PurchaseVerificationResult.Pending
            response.retryable -> PurchaseVerificationResult.RetryableFailure
            else -> PurchaseVerificationResult.Rejected
        }
    },
    config = GoogleBillingConfig(
        enabled = !BuildConfig.DEBUG
    )
)

billingManager.start()
```

`start()` connects and restores owned purchases. With the default configuration,
the manager also restores purchases whenever the application process returns to
the foreground. It observes `ProcessLifecycleOwner`, not every Activity.

## Launch A Purchase

Create a fresh business order first, then pass its ID to Google Play:

```kotlin
val result = billingManager.launchPurchase(
    activity = activity,
    productId = "google_99",
    businessOrderId = order.id.toString()
)
```

The library sends:

- `obfuscatedAccountId = current account ID`
- `obfuscatedProfileId = business order ID`

Both values must be non-empty and at most 64 UTF-8 bytes.

## Observe Results

```kotlin
applicationScope.launch {
    billingManager.events.collect { event ->
        when (event) {
            is GoogleBillingEvent.PurchaseCompleted -> Unit
            is GoogleBillingEvent.PurchasePending -> Unit
            is GoogleBillingEvent.PurchaseRejected -> Unit
            is GoogleBillingEvent.Error -> Unit
        }
    }
}
```

## Hilt Example

The library itself does not depend on Hilt. A host project can provide it as a
singleton:

```kotlin
@Module
@InstallIn(SingletonComponent::class)
object BillingModule {
    @Provides
    @Singleton
    fun provideBillingManager(
        @ApplicationContext context: Context,
        session: Session,
        verifier: AppGooglePurchaseVerifier
    ): ApexGoogleBillingManager {
        return ApexGoogleBillingManager(
            context = context,
            accountProvider = BillingAccountProvider {
                session.currentUserId?.toString()
            },
            purchaseVerifier = verifier
        )
    }
}
```

## Verification Rule

`PurchaseVerificationResult.Verified` is the boundary that permits consumption.
The backend implementation must persist the purchase token, enforce idempotency,
and grant the product before returning `Verified`. A network-only validation that
does not fulfil the order is not sufficient, because consumed purchases no longer
appear in `queryPurchasesAsync`.

Call `release()` only when the manager instance is permanently retired. A released
manager cannot be restarted.
