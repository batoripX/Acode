package com.foxdebug.iap

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.foxdebug.acode.runtime.BridgeContext
import com.foxdebug.acode.runtime.Callback
import com.foxdebug.acode.runtime.Payload
import com.foxdebug.acode.runtime.Service
import java.lang.ref.WeakReference
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

class Iap : Service() {
    private var billingClient: BillingClient? = null
    private var contextRef: WeakReference<Context>? = null
    private var activityRef: WeakReference<Activity>? = null
    private var purchaseUpdated: Callback? = null
    private val purchaseFlow = PurchaseFlow()

    override fun initialize(bridgeContext: BridgeContext) {
        super.initialize(bridgeContext)
        contextRef = WeakReference(host?.context)
        activityRef = WeakReference(host?.activity)
        billingClient = createBillingClient()
    }

    override fun onPause(multitasking: Boolean) {
        purchaseFlow.onPause()
    }

    override fun onResume(multitasking: Boolean) {
        purchaseFlow.onResume()
    }

    @Throws(JSONException::class)
    override fun execute(
        action: String,
        args: JSONArray,
        callbackContext: Callback
    ): Boolean {
        val arg1 = getString(args, 0)

        when (action) {
            "startConnection",
            "getProducts",
            "setPurchaseUpdatedListener",
            "purchase",
            "consume",
            "getPurchases" -> Unit
            else -> return false
        }

        val executor = host?.threadPool ?: return false
        executor.execute {
            when (action) {
                "startConnection" -> startConnection(callbackContext)
                "getProducts" -> getProducts(getStringList(args, 0), callbackContext)
                "setPurchaseUpdatedListener" -> setPurchaseUpdatedListener(callbackContext)
                "purchase" -> purchase(arg1, callbackContext)
                "consume" -> consume(arg1, callbackContext)
                "getPurchases" -> getPurchases(callbackContext)
            }
        }
        return true
    }

    private fun createBillingClient(): BillingClient? {
        val context = contextRef?.get() ?: return null
        return BillingClient.newBuilder(context)
            .enablePendingPurchases(
                PendingPurchasesParams.newBuilder()
                    .enableOneTimeProducts()
                    .build()
            )
            .setListener(
                PurchasesUpdatedListener { billingResult, purchases ->
                    var updatedProducts: MutableList<String>? = null
                    try {
                        var responseCode = billingResult.responseCode
                        if (responseCode == BillingResponseCode.OK && purchases.isNullOrEmpty()) {
                            responseCode = BillingResponseCode.ERROR
                        }

                        if (responseCode == BillingResponseCode.OK && purchases != null) {
                            updatedProducts = mutableListOf()
                            val result = JSONArray()
                            for (purchase in purchases) {
                                updatedProducts.addAll(purchase.products)
                                result.put(purchaseToJson(purchase))
                            }
                            sendPurchasePluginResult(Payload(Payload.Status.OK, result))
                        } else {
                            sendPurchasePluginResult(Payload(Payload.Status.ERROR, responseCode))
                        }
                    } catch (e: JSONException) {
                        updatedProducts = null
                        sendPurchasePluginResult(Payload(Payload.Status.ERROR, e.message))
                    } finally {
                        // Queue the outcome before allowing another flow to own JS errors.
                        purchaseFlow.finishUpdate(updatedProducts)
                    }
                }
            )
            .build()
    }

    private fun setPurchaseUpdatedListener(callbackContext: Callback) {
        purchaseUpdated = callbackContext
    }

    private fun consume(token: String?, callbackContext: Callback) {
        if (token.isNullOrEmpty()) {
            callbackContext.error("Purchase token cannot be null or empty")
            return
        }
        val client = billingClient ?: run {
            callbackContext.error("Billing client is not connected")
            return
        }

        val consumeParams = ConsumeParams.newBuilder()
            .setPurchaseToken(token)
            .build()

        client.consumeAsync(consumeParams) { billingResult, _ ->
            val responseCode = billingResult.responseCode
            if (responseCode == BillingResponseCode.OK) {
                callbackContext.success(responseCode)
            } else {
                callbackContext.error(responseCode)
            }
        }
    }

    private fun startConnection(callbackContext: Callback) {
        try {
            val client = billingClient ?: createBillingClient()?.also { billingClient = it }
            if (client == null) {
                callbackContext.error("Context is not available")
                return
            }

            client.startConnection(
                object : BillingClientStateListener {
                    override fun onBillingSetupFinished(billingResult: BillingResult) {
                        val responseCode = billingResult.responseCode
                        if (responseCode == BillingResponseCode.OK) {
                            callbackContext.success(responseCode)
                        } else {
                            callbackContext.error(responseCode)
                        }
                    }

                    override fun onBillingServiceDisconnected() {
                        callbackContext.error("Billing service disconnected")
                    }
                }
            )
        } catch (e: SecurityException) {
            callbackContext.error(e.message)
        }
    }

    private fun getProducts(idList: List<String>?, callbackContext: Callback) {
        val client = billingClient ?: run {
            billingClient = createBillingClient()
            callbackContext.error("Billing client is not connected")
            return
        }

        if (idList.isNullOrEmpty()) {
            callbackContext.success(JSONArray())
            return
        }

        val productList = idList.map { productId ->
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(productId)
                .setProductType(BillingClient.ProductType.INAPP)
                .build()
        }

        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(productList)
            .build()

        client.queryProductDetailsAsync(params) { billingResult, queryProductDetailsResult ->
            try {
                val responseCode = billingResult.responseCode
                if (responseCode == BillingResponseCode.OK) {
                    val products = JSONArray()
                    for (productDetails in queryProductDetailsResult.productDetailsList) {
                        val product = JSONObject()
                        productDetails.oneTimePurchaseOfferDetails?.let { offerDetails ->
                            product.put("productId", productDetails.productId)
                            product.put("title", productDetails.title)
                            product.put("description", productDetails.description)
                            product.put("price", offerDetails.formattedPrice)
                            product.put("priceAmountMicros", offerDetails.priceAmountMicros)
                            product.put("priceCurrencyCode", offerDetails.priceCurrencyCode)
                            product.put("type", productDetails.productType)
                        }
                        products.put(product)
                    }
                    callbackContext.success(products)
                } else {
                    callbackContext.error(responseCode)
                }
            } catch (e: JSONException) {
                callbackContext.error(e.message)
            }
        }
    }
    private fun purchase(productIdOrJson: String?, callbackContext: Callback) {
        if (productIdOrJson.isNullOrBlank()) {
            callbackContext.error("Product ID cannot be null or empty")
            return
        }

        val client = billingClient ?: run {
            callbackContext.error("Billing client is not connected")
            return
        }

        val activity = activityRef?.get()
        val attempt = purchaseFlow.begin(
            productIdOrJson,
            activity != null && activity.hasWindowFocus()
        )
        if (attempt == null) {
            callbackContext.error(BillingResponseCode.DEVELOPER_ERROR)
            return
        }

        try {
            val productList = listOf(
                QueryProductDetailsParams.Product.newBuilder()
                    .setProductId(productIdOrJson)
                    .setProductType(BillingClient.ProductType.INAPP)
                    .build()
            )

            val params = QueryProductDetailsParams.newBuilder()
                .setProductList(productList)
                .build()

            client.queryProductDetailsAsync(params) { billingResult, queryProductDetailsResult ->
                var launched = false
                try {
                    if (billingResult.responseCode == BillingResponseCode.OK) {
                        val productDetailsList = queryProductDetailsResult.productDetailsList
                        if (productDetailsList.isNotEmpty()) {
                            val productDetails = productDetailsList[0]
                            if (!purchaseFlow.launch(attempt)) {
                                callbackContext.error(BillingResponseCode.ERROR)
                                return@queryProductDetailsAsync
                            }

                            val currentActivity = activityRef?.get()
                            if (currentActivity == null || currentActivity.isFinishing) {
                                callbackContext.error(BillingResponseCode.ERROR)
                                return@queryProductDetailsAsync
                            }

                            val flowParams = BillingFlowParams.newBuilder()
                                .setProductDetailsParamsList(
                                    listOf(
                                        BillingFlowParams.ProductDetailsParams.newBuilder()
                                            .setProductDetails(productDetails)
                                            .build()
                                    )
                                )
                                .build()

                            val result = client.launchBillingFlow(currentActivity, flowParams)
                            val responseCode = result.responseCode
                            if (responseCode == BillingResponseCode.OK) {
                                launched = true
                                callbackContext.success()
                            } else {
                                callbackContext.error(responseCode)
                            }
                        } else {
                            callbackContext.error("No product details found for: $productIdOrJson")
                        }
                    } else {
                        callbackContext.error(billingResult.responseCode)
                    }
                } catch (e: Exception) {
                    callbackContext.error("Purchase error: ${e.message}")
                } finally {
                    if (!launched) {
                        purchaseFlow.finish(attempt)
                    }
                }
            }
        } catch (e: Exception) {
            callbackContext.error("Purchase error: ${e.message}")
            purchaseFlow.finish(attempt)
        }
    }

    private fun getPurchases(callbackContext: Callback) {
        val client = billingClient ?: run {
            billingClient = createBillingClient()
            callbackContext.error("Billing client is not connected")
            return
        }

        val recoveryAttempt = purchaseFlow.recoveryAttempt()
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()

        client.queryPurchasesAsync(params) { billingResult, purchasesList ->
            try {
                val responseCode = billingResult.responseCode
                if (responseCode == BillingResponseCode.OK) {
                    val purchases = JSONArray()
                    for (purchase in purchasesList) {
                        purchases.put(purchaseToJson(purchase))
                    }
                    val activity = activityRef?.get()
                    // Reconcile a lost outcome only after returning from the store UI.
                    if (recoveryAttempt != null) {
                        purchaseFlow.finishRecovery(
                            recoveryAttempt,
                            activity != null && activity.hasWindowFocus()
                        )
                    }
                    callbackContext.success(purchases)
                } else {
                    callbackContext.error(responseCode)
                }
            } catch (e: JSONException) {
                callbackContext.error(e.message)
            }
        }
    }

    @Throws(JSONException::class)
    private fun purchaseToJson(purchase: Purchase): JSONObject {
        val skuArray = JSONArray().apply {
            for (product in purchase.products) {
                put(product)
            }
        }

        return JSONObject().apply {
            put("productIds", skuArray)
            put("orderId", purchase.orderId)
            put("signature", purchase.signature)
            put("purchaseTime", purchase.purchaseTime)
            put("purchaseToken", purchase.purchaseToken)
            put("purchaseState", purchase.purchaseState)
            put("isAcknowledged", purchase.isAcknowledged)
            put("developerPayload", purchase.developerPayload)
        }
    }

    private fun sendPurchasePluginResult(result: Payload) {
        purchaseUpdated?.let { listener ->
            result.keepCallback = true
            listener.sendPayload(result)
        }
    }

    private fun getString(args: JSONArray, index: Int): String? =
        try {
            args.getString(index)
        } catch (_: JSONException) {
            null
        }

    private fun getStringList(args: JSONArray, index: Int): List<String>? =
        try {
            val array = args.getJSONArray(index)
            List(array.length()) { i -> array.getString(i) }
        } catch (_: JSONException) {
            null
        }
}
