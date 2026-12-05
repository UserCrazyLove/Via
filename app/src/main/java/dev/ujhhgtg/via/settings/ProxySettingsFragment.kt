package dev.ujhhgtg.via.settings

import android.os.Bundle
import android.view.View
import dev.ujhhgtg.via.R
import dev.ujhhgtg.via.data.BrowserPreferences
import dev.ujhhgtg.via.proxy.ProxyEndpoint
import dev.ujhhgtg.via.proxy.ProxyManager
import dev.ujhhgtg.via.ui.ViaToast
import dev.ujhhgtg.via.ui.dialog.ViaDialog

/** Settings -> Advanced -> Proxy: one address, applied to both engines through the app's loopback proxy. */
class ProxySettingsFragment : SettingsListFragment() {
    private lateinit var preferences: BrowserPreferences
    private lateinit var rows: SettingsRowsAdapter

    override fun configureToolbar(toolbar: SettingsToolbar) = toolbar.setTitle(R.string.settings_proxy)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        preferences = BrowserPreferences(requireContext())
        rows = SettingsRowsAdapter(::clicked)
        list.adapter = rows
        bindRows()
    }

    private fun bindRows() = rows.submit(buildList {
        add(SettingsToggleRow(0, getString(R.string.settings_proxy_enable), checked = preferences.proxyEnabled))
        // The credentials stay out of the list; only the editor shows the full address.
        val address = ProxyEndpoint.parse(preferences.proxyUrl)?.display().orEmpty()
        add(
            SettingsRow(
                1,
                getString(R.string.settings_proxy_server),
                address.takeIf(String::isNotEmpty) ?: getString(R.string.settings_proxy_server_none),
            )
        )
        add(
            SettingsRow(
                2,
                getString(R.string.settings_proxy_formats),
                getString(R.string.settings_proxy_formats_description),
                disabled = true,
            )
        )
    })

    private fun clicked(row: SettingsRow) {
        when (row.id) {
            0 -> {
                val enabled = !(row as SettingsToggleRow).checked
                if (enabled && preferences.proxyUrl.isBlank()) editAddress() else {
                    preferences.proxyEnabled = enabled
                    ProxyManager.apply(requireContext())
                }
            }
            1 -> editAddress()
        }
        bindRows()
    }

    private fun editAddress() {
        ViaDialog(requireActivity()).title(R.string.settings_proxy_server)
            .input(preferences.proxyUrl, getString(R.string.settings_proxy_server_hint), 1)
            .canceledOnTouchOutside(false)
            .positive(android.R.string.ok) { _, result ->
                val address = result.edit?.firstOrNull().orEmpty().trim()
                if (address.isNotEmpty() && ProxyEndpoint.parse(address) == null) {
                    ViaToast.makeText(requireContext(), R.string.settings_proxy_invalid, ViaToast.LENGTH_SHORT).show()
                    return@positive
                }
                preferences.proxyUrl = address
                preferences.proxyEnabled = address.isNotEmpty()
                ProxyManager.apply(requireContext())
                bindRows()
            }
            .negative(android.R.string.cancel)
            .show()
    }
}
