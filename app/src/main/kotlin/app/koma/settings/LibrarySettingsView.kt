package app.koma.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.koma.AppContainer
import app.koma.R
import app.koma.data.UpdateInterval
import app.koma.ui.GroupRow
import app.koma.ui.SettingsGroup
import app.koma.ui.SettingsRadioRow
import app.koma.ui.SettingsSection
import app.koma.ui.SettingsSwitchRow

/** The library's update restrictions and content settings. */
@Composable
internal fun LibrarySettingsView(container: AppContainer) {
    val model = viewModel { AutoUpdateViewModel(container.autoUpdate) }
    val page by model.page.collectAsStateWithLifecycle()
    val settings = page.settings
    SettingsSection("Automatic updates", R.drawable.ic_refresh) {
        Column(Modifier.selectableGroup().testTag("auto-update")) {
            SettingsGroup(
                UpdateInterval.entries.map { interval ->
                    GroupRow { shape ->
                        SettingsRadioRow(
                            title = intervalLabel(interval),
                            shape = shape,
                            tag = "auto-update-${interval.name.lowercase()}",
                            selected = settings.interval == interval,
                            onSelect = { model.setInterval(interval) },
                        )
                    }
                }
            )
        }
    }
    SettingsSection("Restrictions", R.drawable.ic_filter_list) {
        SettingsGroup(
            listOf(
                GroupRow { shape ->
                    SettingsSwitchRow(
                        title = "Wi-Fi only",
                        icon = R.drawable.ic_wifi,
                        shape = shape,
                        tag = "auto-update-wifi",
                        checked = settings.wifiOnly,
                        onCheckedChange = model::setWifiOnly,
                        subtitle = "Skips updates on mobile data",
                        enabled = page.restrictionsEnabled,
                    )
                },
                GroupRow { shape ->
                    SettingsSwitchRow(
                        title = "While charging",
                        icon = R.drawable.ic_battery_charging,
                        shape = shape,
                        tag = "auto-update-charging",
                        checked = settings.charging,
                        onCheckedChange = model::setCharging,
                        subtitle = "Waits until the device charges",
                        enabled = page.restrictionsEnabled,
                    )
                },
                GroupRow { shape ->
                    SettingsSwitchRow(
                        title = "Battery not low",
                        icon = R.drawable.ic_battery,
                        shape = shape,
                        tag = "auto-update-battery",
                        checked = settings.batteryNotLow,
                        onCheckedChange = model::setBatteryNotLow,
                        subtitle = "Waits while the battery is low",
                        enabled = page.restrictionsEnabled,
                    )
                },
            )
        )
    }
    val hideAdult by container.discover.hideAdult.collectAsStateWithLifecycle()
    SettingsSection("Content", R.drawable.ic_filter_list) {
        SettingsGroup(
            listOf(
                GroupRow { shape ->
                    SettingsSwitchRow(
                        title = "Hide adult titles",
                        icon = R.drawable.ic_filter_list,
                        shape = shape,
                        tag = "discover-hide-adult",
                        checked = hideAdult,
                        onCheckedChange = container.discover::setHideAdult,
                        subtitle = "Applies to Discover and search",
                    )
                }
            )
        )
    }
}
