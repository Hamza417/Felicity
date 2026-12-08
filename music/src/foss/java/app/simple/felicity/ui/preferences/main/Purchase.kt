package app.simple.felicity.ui.preferences.main

import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.util.Log
import android.view.View
import androidx.core.net.toUri
import app.simple.felicity.R
import app.simple.felicity.dialogs.app.GumroadLicenseKey.Companion.showGumroadLicenseKey
import app.simple.felicity.dialogs.app.Warning.Companion.showWarning
import app.simple.felicity.enums.PreferenceType
import app.simple.felicity.extensions.fragments.BasePreferenceFragment
import app.simple.felicity.manager.SharedPreferences.registerEncryptedSharedPreferencesListener
import app.simple.felicity.manager.SharedPreferences.unregisterEncryptedSharedPreferencesListener
import app.simple.felicity.models.Preference
import app.simple.felicity.preferences.TrialPreferences

class Purchase : BasePreferenceFragment() {

    override val titleRes: Int
        get() = R.string.purchase

    override val iconRes: Int
        get() = R.drawable.ic_sell

    override fun getPreferencesList(): List<Preference> {
        return createPurchasePanel()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        registerEncryptedSharedPreferencesListener() // listen to encrypted prefs calls
    }

    private fun createPurchasePanel(): MutableList<Preference> {
        val preferences = mutableListOf<Preference>()

        val trialHeader = Preference(
                title = R.string.trial,
                type = PreferenceType.SUB_HEADER
        )

        val trialIcon = if (TrialPreferences.isWithinTrialPeriod()) {
            R.drawable.ic_hourglass_top
        } else {
            R.drawable.ic_hourglass_bottom
        }

        val trialPeriod = Preference(
                title = R.string.trial_period,
                summary = getString(R.string.trial_period_summary, TrialPreferences.getDaysLeft()),
                icon = trialIcon,
                type = PreferenceType.NORMAL
        )

        val gumroadHeader = Preference(
                title = R.string.gumroad,
                type = PreferenceType.SUB_HEADER
        )

        val purchaseHeader = Preference(
                title = R.string.gumroad,
                summary = R.string.support_development_summary,
                icon = R.drawable.ic_gumroad,
                type = PreferenceType.LINK,
                onPreferenceAction = { view, callback ->
                    val intent = Intent(Intent.ACTION_VIEW, "https://hamza417.gumroad.com/l/Felicity/".toUri())
                    startActivity(intent)
                }
        )

        val bundleHeader = Preference(
                title = R.string.felicity_inure_bundle,
                summary = R.string.felicity_inure_bundle_summary,
                icon = R.drawable.ic_gumroad,
                type = PreferenceType.LINK,
                onPreferenceAction = { view, callback ->
                    val intent = Intent(Intent.ACTION_VIEW, "https://hamza417.gumroad.com/l/inure_felicity".toUri())
                    startActivity(intent)
                }
        )

        val purchase = Preference(
                title = R.string.enter_license_key,
                summary = R.string.enter_license_key_summary,
                icon = R.drawable.ic_key,
                type = PreferenceType.DIALOG,
                onPreferenceAction = { view, callback ->
                    childFragmentManager.showGumroadLicenseKey()
                }
        )

        val playstoreHeader = Preference(
                title = R.string.play_store,
                type = PreferenceType.SUB_HEADER
        )

        val playStoreInfo = Preference(
                title = R.string.play_store_foss_purchase_info,
                type = PreferenceType.WARN
        )

        val playStoreLink = Preference(
                title = R.string.playstore_link,
                summary = R.string.playstore_link_summary,
                icon = R.drawable.ic_play_store,
                type = PreferenceType.LINK,
                onPreferenceAction = { view, callback ->
                    val intent = Intent(Intent.ACTION_VIEW, "https://play.google.com/store/apps/details?id=app.simple.felicity".toUri())
                    startActivity(intent)
                }
        )

        preferences.add(trialHeader)
        preferences.add(trialPeriod)
        preferences.add(gumroadHeader)
        preferences.add(purchaseHeader)
        preferences.add(bundleHeader)
        preferences.add(purchase)
        preferences.add(playstoreHeader)
        preferences.add(playStoreInfo)
        preferences.add(playStoreLink)

        return preferences
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        super.onSharedPreferenceChanged(sharedPreferences, key)
        Log.d(TAG, "onSharedPreferenceChanged: $key")

        when (key) {
            TrialPreferences.IS_FULL_VERSION_ENABLED -> {
                if (TrialPreferences.isAppFullVersionEnabled()) {
                    parentFragmentManager.showWarning(R.string.purchase_complete)
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterEncryptedSharedPreferencesListener() // stop listening to encrypted prefs calls
    }

    companion object {
        fun newInstance(): Purchase {
            val args = Bundle()
            val fragment = Purchase()
            fragment.arguments = args
            return fragment
        }

        const val TAG = "Purchase"
    }
}