package app.simple.felicity.viewmodels

import android.app.Application
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.Observer
import app.simple.felicity.manager.SharedPreferences
import app.simple.felicity.preferences.TrialPreferences
import app.simple.felicity.utils.Security
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.AcknowledgePurchaseResponseListener
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.PurchasesResponseListener
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Pins the "acknowledge before entitlement" rule in the Play flavour.
 * A valid signature alone must not unlock the app when acknowledgement fails.
 */
class PurchaseViewModelTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private lateinit var billingClient: BillingClient
    private lateinit var builder: BillingClient.Builder

    @Before
    fun setUp() {
        val application = mockk<Application>(relaxed = true)
        every { application.applicationContext } returns application

        billingClient = mockk(relaxed = true)
        builder = mockk(relaxed = true)

        mockkStatic(BillingClient::class)
        every { BillingClient.newBuilder(application) } returns builder
        every { builder.setListener(any()) } returns builder
        every { builder.enablePendingPurchases(any<PendingPurchasesParams>()) } returns builder
        every { builder.build() } returns billingClient
        every { billingClient.isReady } returns true

        val connectionListener = slot<BillingClientStateListener>()
        every { billingClient.startConnection(capture(connectionListener)) } answers {
            connectionListener.captured.onBillingSetupFinished(
                    BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
            )
        }

        mockkObject(Security)
        mockkObject(TrialPreferences)
        mockkObject(SharedPreferences)
        every { SharedPreferences.registerListener(any()) } just runs
        every { SharedPreferences.unregisterListener(any()) } just runs
        every { Security.verifyPurchase(any(), any(), any()) } returns true

        viewModel = PurchaseViewModel(application)
    }

    private lateinit var viewModel: PurchaseViewModel

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `failed acknowledgement must not grant the licence`() {
        val purchase = mockk<Purchase>(relaxed = true)
        every { purchase.purchaseState } returns Purchase.PurchaseState.PURCHASED
        every { purchase.originalJson } returns """{"productId":"felicity_full_version"}"""
        every { purchase.signature } returns "signature"
        every { purchase.isAcknowledged } returns false
        every { purchase.purchaseToken } returns "token"
        every { purchase.products } returns listOf("felicity_full_version")

        val queryListener = slot<PurchasesResponseListener>()
        every {
            billingClient.queryPurchasesAsync(any<QueryPurchasesParams>(), capture(queryListener))
        } answers {
            queryListener.captured.onQueryPurchasesResponse(
                    BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build(),
                    listOf(purchase)
            )
        }

        val acknowledgeListener = slot<AcknowledgePurchaseResponseListener>()
        every { billingClient.acknowledgePurchase(any<AcknowledgePurchaseParams>(), capture(acknowledgeListener)) } answers {
            acknowledgeListener.captured.onAcknowledgePurchaseResponse(
                    BillingResult.newBuilder()
                        .setResponseCode(BillingClient.BillingResponseCode.ERROR)
                        .setDebugMessage("acknowledgement failed")
                        .build()
            )
        }

        val successObserver = mockk<Observer<Boolean>>(relaxed = true)
        viewModel.purchaseSuccess.observeForever(successObserver)

        viewModel.restorePurchase()

        verify(exactly = 0) { TrialPreferences.setFullVersion(true) }
        verify(exactly = 0) { successObserver.onChanged(true) }
        assertFalse(viewModel.purchaseSuccess.value == true)
    }
}
