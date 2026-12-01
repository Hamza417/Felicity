package app.simple.felicity.viewmodels

import android.app.Application
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.Observer
import app.simple.felicity.BuildConfig
import app.simple.felicity.preferences.TrialPreferences
import app.simple.felicity.utils.Security
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.AcknowledgePurchaseResponseListener
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.PurchasesResponseListener
import io.mockk.runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import app.simple.felicity.manager.SharedPreferences
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class PurchaseViewModelTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private lateinit var viewModel: PurchaseViewModel
    private lateinit var application: Application
    private lateinit var billingClient: BillingClient
    private lateinit var billingClientBuilder: BillingClient.Builder

    @Before
    fun setup() {
        application = mockk(relaxed = true)
        billingClient = mockk(relaxed = true)
        billingClientBuilder = mockk(relaxed = true)

        mockkStatic(BillingClient::class)
        every { BillingClient.newBuilder(any()) } returns billingClientBuilder
        every { billingClientBuilder.setListener(any()) } returns billingClientBuilder
        every { billingClientBuilder.enablePendingPurchases(any()) } returns billingClientBuilder
        every { billingClientBuilder.build() } returns billingClient

        every { billingClient.isReady } returns true

        // For connectToBillingService
        val listenerSlot = slot<BillingClientStateListener>()
        every { billingClient.startConnection(capture(listenerSlot)) } answers {
            val result = BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
            listenerSlot.captured.onBillingSetupFinished(result)
        }

        mockkObject(Security)
        mockkObject(TrialPreferences)
        mockkObject(SharedPreferences)
        every { SharedPreferences.registerListener(any()) } just runs
        every { TrialPreferences.setFullVersion(any()) } returns true

        viewModel = PurchaseViewModel(application)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun testAckFailureDoesNotGrant() {
        val purchase = mockk<Purchase>(relaxed = true)
        every { purchase.purchaseState } returns Purchase.PurchaseState.PURCHASED
        every { purchase.originalJson } returns "{}"
        every { purchase.signature } returns "sig"
        every { purchase.isAcknowledged } returns false
        every { purchase.purchaseToken } returns "token"
        every { purchase.products } returns listOf("felicity_full_version")

        every { Security.verifyPurchase(any(), any(), any()) } returns true

        val querySlot = slot<PurchasesResponseListener>()
        every { billingClient.queryPurchasesAsync(any<QueryPurchasesParams>(), capture(querySlot)) } answers {
            val result = BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
            querySlot.captured.onQueryPurchasesResponse(result, listOf(purchase))
        }

        val ackSlot = slot<AcknowledgePurchaseResponseListener>()
        every { billingClient.acknowledgePurchase(any(), capture(ackSlot)) } answers {
            val result = BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.ERROR).build()
            ackSlot.captured.onAcknowledgePurchaseResponse(result)
        }

        val successObserver = mockk<Observer<Boolean>>(relaxed = true)
        viewModel.purchaseSuccess.observeForever(successObserver)

        viewModel.restorePurchase()

        verify(exactly = 0) { TrialPreferences.setFullVersion(true) }
        verify(exactly = 0) { successObserver.onChanged(true) }
    }
}
