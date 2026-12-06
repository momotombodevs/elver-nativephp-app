<native:top-bar title="{{ __('ui.settings.title') }}" back />

<native:list ref="settings-screen" class="w-full h-full bg-theme-background" plain separator>
    <native:list-section header="{{ __('ui.settings.appearance') }}" footer="{{ __('ui.settings.system_description') }}">
        <native:list-item
            ref="settings-appearance"
            headline="{{ __('ui.settings.theme') }}"
            supporting="{{ $appearanceMode }}"
            leadingIcon="palette"
            :trailing-menu="$this->appearanceMenu()"
            trailing-a11y-label="{{ __('ui.settings.theme') }}"
            :a11y-label="__('ui.settings.theme') . ': ' . $appearanceMode"
        />
    </native:list-section>

    <native:list-section header="{{ __('ui.settings.language') }}">
        <native:list-item
            ref="settings-locale"
            headline="{{ __('ui.settings.app_language') }}"
            supporting="{{ $localeChoice }}"
            leadingIcon="translate"
            :trailing-menu="$this->localeMenu()"
            trailing-a11y-label="{{ __('ui.settings.app_language') }}"
            :a11y-label="__('ui.settings.app_language') . ': ' . $localeChoice"
        />
    </native:list-section>

    <native:list-section header="{{ __('ui.settings.weather') }}">
        @if ($this->locationOptions === [])
            <native:list-item
                ref="settings-default-location"
                headline="{{ __('ui.settings.primary_location') }}"
                supporting="{{ __('ui.settings.choose_primary_location') }}"
                leadingIcon="location_on"
                trailingIcon="forward"
                @navigate="'/locations/add'"
            />
        @else
            <native:list-item
                ref="settings-default-location"
                headline="{{ __('ui.settings.primary_location') }}"
                supporting="{{ $defaultLocationChoice }}"
                leadingIcon="location_on"
                :trailing-menu="$this->locationMenu()"
                trailing-a11y-label="{{ __('ui.settings.primary_location') }}"
                :a11y-label="__('ui.settings.primary_location') . ': ' . $defaultLocationChoice"
            />
        @endif
        <native:list-item
            ref="settings-units"
            headline="{{ __('ui.settings.units') }}"
            supporting="{{ $unitsChoice }}"
            leadingIcon="device_thermostat"
            :trailing-menu="$this->unitsMenu()"
            trailing-a11y-label="{{ __('ui.settings.units') }}"
            :a11y-label="__('ui.settings.units') . ': ' . $unitsChoice"
        />
    </native:list-section>

    <native:list-section header="{{ __('ui.settings.alerts') }}" footer="{{ __('ui.settings.notification_note') }}">
        <native:list-item
            ref="settings-manage-alerts"
            headline="{{ __('ui.settings.manage_alerts') }}"
            leadingIcon="notifications"
            trailingIcon="forward"
            @navigate="'/alerts'"
        />
        <native:row ref="settings-notifications" class="w-full items-center justify-between gap-4 px-4 py-3">
            <native:text class="flex-1 text-base text-theme-on-surface">{{ __('ui.settings.local_notifications') }}</native:text>
            <native:toggle native:model="notificationsEnabled" :a11y-label="__('ui.settings.local_notifications')" />
        </native:row>
        <native:row ref="settings-custom-alerts" class="w-full items-center justify-between gap-4 px-4 py-3">
            <native:text class="flex-1 text-base text-theme-on-surface">{{ __('ui.settings.custom_alerts') }}</native:text>
            <native:toggle native:model="notificationCustomAlerts" :a11y-label="__('ui.settings.custom_alerts')" />
        </native:row>
    </native:list-section>

    <native:list-section header="{{ __('ui.settings.automatic_tips') }}" footer="{{ __('ui.settings.automatic_tips_note') }}">
        <native:row ref="settings-tip-heat-humidity" class="w-full items-center justify-between gap-4 px-4 py-3">
            <native:text class="flex-1 text-base text-theme-on-surface">{{ __('ui.settings.tip_heat_humidity') }}</native:text>
            <native:toggle native:model="notificationHeatHumidity" :a11y-label="__('ui.settings.tip_heat_humidity')" />
        </native:row>
        <native:row ref="settings-tip-uv-high" class="w-full items-center justify-between gap-4 px-4 py-3">
            <native:text class="flex-1 text-base text-theme-on-surface">{{ __('ui.settings.tip_uv_high') }}</native:text>
            <native:toggle native:model="notificationUvHigh" :a11y-label="__('ui.settings.tip_uv_high')" />
        </native:row>
        <native:row ref="settings-tip-rain-soon" class="w-full items-center justify-between gap-4 px-4 py-3">
            <native:text class="flex-1 text-base text-theme-on-surface">{{ __('ui.settings.tip_rain_soon') }}</native:text>
            <native:toggle native:model="notificationRainSoon" :a11y-label="__('ui.settings.tip_rain_soon')" />
        </native:row>
        <native:row ref="settings-tip-strong-wind" class="w-full items-center justify-between gap-4 px-4 py-3">
            <native:text class="flex-1 text-base text-theme-on-surface">{{ __('ui.settings.tip_strong_wind') }}</native:text>
            <native:toggle native:model="notificationStrongWind" :a11y-label="__('ui.settings.tip_strong_wind')" />
        </native:row>
        <native:row ref="settings-tip-temperature-change" class="w-full items-center justify-between gap-4 px-4 py-3">
            <native:text class="flex-1 text-base text-theme-on-surface">{{ __('ui.settings.tip_temperature_change') }}</native:text>
            <native:toggle native:model="notificationRapidTemperatureChange" :a11y-label="__('ui.settings.tip_temperature_change')" />
        </native:row>
    </native:list-section>

    <native:list-section header="{{ __('ui.settings.permissions') }}">
        @if ($notificationPermissionGranted === true)
            <native:list-item
                ref="settings-notification-status"
                headline="{{ __('ui.settings.system_notifications_active') }}"
                leadingIcon="check_circle"
            />
        @elseif ($notificationPermissionGranted === false)
            <native:list-item
                ref="settings-notification-permission"
                headline="{{ __('ui.settings.enable_configured_notifications') }}"
                supporting="{{ __('ui.common.app_settings') }}"
                leadingIcon="notifications_off"
                trailingIcon="forward"
                @tap="openNotificationSettings"
            />
        @else
            <native:column
                ref="settings-notification-checking"
                class="w-full items-center justify-center py-4"
            >
                <native:activity-indicator
                    ref="settings-notification-checking-indicator"
                    a11y-label="{{ __('ui.common.checking_permissions') }}"
                />
            </native:column>
        @endif
    </native:list-section>
</native:list>
