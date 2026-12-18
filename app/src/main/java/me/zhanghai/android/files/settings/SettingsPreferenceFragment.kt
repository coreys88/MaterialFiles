/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.settings

import android.os.Build
import android.os.Bundle
import me.zhanghai.android.files.R
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.custom.ThemeColor
import me.zhanghai.android.files.theme.night.NightMode
import me.zhanghai.android.files.theme.night.NightModeHelper
import me.zhanghai.android.files.ui.PreferenceFragmentCompat
import me.zhanghai.android.files.upstream.UpstreamUpdateChecker

class SettingsPreferenceFragment : PreferenceFragmentCompat() {
    private lateinit var localePreference: LocalePreference

    override fun onCreatePreferencesFix(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.settings)

        localePreference = preferenceScreen.findPreference(getString(R.string.pref_key_locale))!!
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            localePreference.setApplicationLocalesPre33 = { locales ->
                val activity = requireActivity() as SettingsActivity
                activity.setApplicationLocalesPre33(locales)
            }
        }
        setUpUpstreamUpdatePreferences()
    }

    // Files+: notify about and check for updates of the original Material Files.
    private fun setUpUpstreamUpdatePreferences() {
        val context = requireContext().applicationContext
        val notify = preferenceScreen.findPreference<androidx.preference.SwitchPreferenceCompat>(
            "upstream_check_enabled"
        )!!
        notify.isChecked = UpstreamUpdateChecker.isEnabled(context)
        notify.setOnPreferenceChangeListener { _, value ->
            UpstreamUpdateChecker.setEnabled(context, value as Boolean)
            true
        }
        val checkNow = preferenceScreen.findPreference<androidx.preference.Preference>(
            "upstream_check_now"
        )!!
        val base = UpstreamUpdateChecker.baseVersion
        fun summaryFor(latest: String?): String = when {
            latest == null -> getString(R.string.upstream_settings_based_on, base)
            UpstreamUpdateChecker.isNewer(latest, base) ->
                getString(R.string.upstream_settings_newer, latest, base)
            else -> getString(R.string.upstream_settings_up_to_date, latest)
        }
        checkNow.summary = summaryFor(UpstreamUpdateChecker.latestVersion(context))
        checkNow.setOnPreferenceClickListener {
            val known = UpstreamUpdateChecker.latestVersion(context)
            if (known != null && UpstreamUpdateChecker.isNewer(known, base)) {
                UpstreamUpdateChecker.openReleasePage(context)
                return@setOnPreferenceClickListener true
            }
            checkNow.summary = getString(R.string.upstream_settings_checking)
            Thread {
                val release = UpstreamUpdateChecker.check(context, notify = false)
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    checkNow.summary = if (release == null) {
                        getString(R.string.upstream_settings_failed, base)
                    } else {
                        summaryFor(release.version)
                    }
                }
            }.start()
            true
        }
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        val viewLifecycleOwner = viewLifecycleOwner
        // The following may end up passing the same lambda instance to the observer because it has
        // no capture, and result in an IllegalArgumentException "Cannot add the same observer with
        // different lifecycles" if activity is finished and instantly started again. To work around
        // this, always use an instance method reference.
        // https://stackoverflow.com/a/27524543
        //Settings.THEME_COLOR.observe(viewLifecycleOwner) { CustomThemeHelper.sync() }
        //Settings.MATERIAL_DESIGN_3.observe(viewLifecycleOwner) { CustomThemeHelper.sync() }
        //Settings.NIGHT_MODE.observe(viewLifecycleOwner) { NightModeHelper.sync() }
        //Settings.BLACK_NIGHT_MODE.observe(viewLifecycleOwner) { CustomThemeHelper.sync() }
        Settings.THEME_COLOR.observe(viewLifecycleOwner, this::onThemeColorChanged)
        Settings.MATERIAL_DESIGN_3.observe(viewLifecycleOwner, this::onMaterialDesign3Changed)
        Settings.NIGHT_MODE.observe(viewLifecycleOwner, this::onNightModeChanged)
        Settings.BLACK_NIGHT_MODE.observe(viewLifecycleOwner, this::onBlackNightModeChanged)
    }

    private fun onThemeColorChanged(themeColor: ThemeColor) {
        CustomThemeHelper.sync()
    }

    private fun onMaterialDesign3Changed(isMaterialDesign3: Boolean) {
        CustomThemeHelper.sync()
    }

    private fun onNightModeChanged(nightMode: NightMode) {
        NightModeHelper.sync()
    }

    private fun onBlackNightModeChanged(blackNightMode: Boolean) {
        CustomThemeHelper.sync()
    }

    override fun onResume() {
        super.onResume()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Refresh locale preference summary because we aren't notified for an external change
            // between system default and the locale that's the current system default.
            localePreference.notifyChanged()
        }
    }
}
