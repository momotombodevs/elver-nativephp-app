<?php

namespace App\NativeComponents;

use App\Domain\Weather\Data\Coordinates;
use App\Models\Location;
use App\Services\Localization\LocalePreferences;
use App\Services\Weather\BackgroundAlertSchedule;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Illuminate\View\View;
use InvalidArgumentException;
use Native\Mobile\Attributes\On;
use Native\Mobile\Edge\Layouts\Builders\TabBarOptions;
use Native\Mobile\Edge\NativeComponent;
use Native\Mobile\Events\Alert\ButtonPressed;
use Native\Mobile\Events\Geolocation\LocationReceived;
use Native\Mobile\Events\Geolocation\PermissionRequestResult;
use Native\Mobile\Facades\Dialog;
use Native\Mobile\Facades\Geolocation;
use Native\Mobile\Facades\System;
use Throwable;

class SavedLocations extends NativeComponent
{
    private const NEARBY_LOCATION_DIALOG_PREFIX = 'nearby-location:';

    private const MINIMUM_DUPLICATE_RADIUS_METERS = 25.0;

    public string $name = '';

    public bool $showAddLocation = false;

    public bool $fullScreenAddLocation = false;

    public bool $locating = false;

    public function mount(): void
    {
        app(LocalePreferences::class)->apply();
    }

    public function navTitle(): string
    {
        return __('ui.locations.title');
    }

    public function tabBarOptions(): ?TabBarOptions
    {
        return $this->fullScreenAddLocation ? TabBarOptions::make()->hidden() : null;
    }

    public string $locationPermission = 'not_determined';

    public ?string $pendingPermissionRequestId = null;

    public ?string $pendingRequestId = null;

    public ?string $error = null;

    public ?string $pendingDeleteAlertId = null;

    public ?string $pendingDeleteLocationId = null;

    public ?string $pendingNearbyLocationId = null;

    public ?float $pendingNearbyLatitude = null;

    public ?float $pendingNearbyLongitude = null;

    public ?string $pendingNearbyName = null;

    public int $locationListVersion = 0;

    public function openAddLocation(): void
    {
        if (! $this->fullScreenAddLocation) {
            $this->navigate('/locations/add');

            return;
        }

        $this->locationListVersion++;
        $this->showAddLocation = true;
        $this->error = null;
        $this->locationPermission = 'not_determined';
    }

    public function closeAddLocation(): void
    {
        if ($this->fullScreenAddLocation) {
            $this->back();

            return;
        }

        $this->showAddLocation = false;
        $this->error = null;

        if (! $this->locating) {
            $this->name = '';
        }

    }

    public function useCurrentLocation(): void
    {
        if ($this->locating) {
            return;
        }

        $this->locating = true;
        $this->error = null;

        $request = Geolocation::requestPermissions();
        $this->pendingPermissionRequestId = $request->getId();
        $request->get();
    }

    #[On(PermissionRequestResult::class)]
    public function permissionRequestResult(
        string $location,
        string $coarseLocation,
        string $fineLocation,
        ?string $error = null,
        ?string $id = null,
    ): void {
        if ($id !== $this->pendingPermissionRequestId) {
            return;
        }

        $this->pendingPermissionRequestId = null;
        $this->locationPermission = $location;

        if ($location !== 'granted') {
            $this->locating = false;
            $this->error = $location === 'permanently_denied'
                ? __('ui.locations.location_settings_error')
                : ($error ?: __('ui.locations.location_permission_error'));

            return;
        }

        $request = Geolocation::getCurrentPosition(fineAccuracy: true);
        $this->pendingRequestId = $request->getId();
        $request->get();
    }

    public function openAppSettings(): void
    {
        System::appSettings();
    }

    #[On(LocationReceived::class)]
    public function locationReceived(
        bool $success,
        ?float $latitude = null,
        ?float $longitude = null,
        ?float $accuracy = null,
        ?string $error = null,
        ?string $id = null,
    ): void {
        if ($id !== $this->pendingRequestId) {
            return;
        }

        $this->locating = false;
        $this->pendingRequestId = null;

        if (! $success || $latitude === null || $longitude === null) {
            $this->error = $error ?: __('ui.locations.location_unavailable');

            return;
        }

        try {
            new Coordinates($latitude, $longitude);
        } catch (InvalidArgumentException) {
            $this->error = __('ui.locations.invalid_coordinates');

            return;
        }

        $duplicate = $this->findNearbyLocation($latitude, $longitude, $accuracy);

        if ($duplicate !== null) {
            $this->pendingNearbyLocationId = $duplicate->id;
            $this->pendingNearbyLatitude = $latitude;
            $this->pendingNearbyLongitude = $longitude;
            $this->pendingNearbyName = trim($this->name) !== '' ? trim($this->name) : null;
            $this->showAddLocation = false;

            Dialog::alert(
                __('ui.locations.nearby_title'),
                __('ui.locations.nearby_message', ['location' => $duplicate->name]),
                [
                    ['label' => __('ui.common.cancel'), 'style' => 'cancel'],
                    ['label' => __('ui.locations.use_existing')],
                    ['label' => __('ui.locations.update_location')],
                ],
            )->id(self::NEARBY_LOCATION_DIALOG_PREFIX.$duplicate->id)->show();

            return;
        }

        try {
            $location = DB::transaction(function () use ($latitude, $longitude): Location {
                $isFirst = ! Location::query()->exists();

                return Location::query()->create([
                    'id' => (string) Str::uuid(),
                    'name' => trim($this->name) !== '' ? trim($this->name) : __('ui.locations.my_location'),
                    'latitude' => $latitude,
                    'longitude' => $longitude,
                    'timezone' => 'UTC',
                    'is_default' => $isFirst,
                    'sort_order' => ((int) Location::query()->max('sort_order')) + 1,
                ]);
            });
        } catch (Throwable $exception) {
            report($exception);
            $this->error = __('ui.locations.save_error');

            return;
        }

        $this->name = '';
        $this->showAddLocation = false;
        app(BackgroundAlertSchedule::class)->sync();
        Dialog::toast(__('ui.locations.location_saved', ['location' => $location->name]), 'short');

        if ($this->fullScreenAddLocation) {
            $this->back();
        }
    }

    public function makeDefault(string $id): void
    {
        $updated = DB::transaction(function () use ($id): bool {
            $location = Location::query()->find($id);

            if ($location === null) {
                return false;
            }

            Location::query()->where('is_default', true)->update(['is_default' => false]);
            $location->update(['is_default' => true]);

            return true;
        });

        if (! $updated) {
            return;
        }

        app(BackgroundAlertSchedule::class)->sync();
        $this->error = null;
        Dialog::toast(__('ui.locations.primary_updated'), 'short');
    }

    public function deleteLocation(string $id): void
    {
        $location = Location::query()->find($id);

        if ($location === null) {
            return;
        }

        $this->pendingDeleteLocationId = $location->id;

        $alert = Dialog::alert(
            __('ui.locations.delete_location'),
            $location->is_default
                ? __('ui.locations.default_delete_message')
                : __('ui.locations.delete_message', ['location' => $location->name]),
            [
                ['label' => __('ui.common.cancel'), 'style' => 'cancel'],
                ['label' => __('ui.common.delete'), 'style' => 'destructive'],
            ],
        );

        $this->pendingDeleteAlertId = $alert->getId();
        $alert->show();
    }

    #[On(ButtonPressed::class)]
    public function deleteConfirmationResult(int $index, string $label, ?string $id = null): void
    {
        if ($id !== null && str_starts_with($id, self::NEARBY_LOCATION_DIALOG_PREFIX)) {
            $this->nearbyLocationDecision($label, $id);

            return;
        }

        if ($id !== $this->pendingDeleteAlertId) {
            return;
        }

        $locationId = $this->pendingDeleteLocationId;
        $this->pendingDeleteAlertId = null;
        $this->pendingDeleteLocationId = null;

        if ($index !== 1 || $label !== __('ui.common.delete') || $locationId === null) {
            return;
        }

        DB::transaction(function () use ($locationId): void {
            $location = Location::query()->find($locationId);

            if ($location === null) {
                return;
            }

            $wasDefault = $location->is_default;
            $location->delete();

            if ($wasDefault) {
                Location::query()
                    ->orderBy('sort_order')
                    ->orderBy('created_at')
                    ->first()?->update(['is_default' => true]);
            }
        }, attempts: 3);

        app(BackgroundAlertSchedule::class)->sync();
        $this->error = null;
        Dialog::toast(__('ui.locations.deleted'), 'short');
    }

    private function nearbyLocationDecision(string $label, string $dialogId): void
    {
        $locationId = substr($dialogId, strlen(self::NEARBY_LOCATION_DIALOG_PREFIX));

        if ($locationId !== $this->pendingNearbyLocationId) {
            return;
        }

        $location = Location::query()->find($locationId);

        if ($location === null) {
            $this->clearPendingNearbyLocation();

            return;
        }

        if ($label === __('ui.locations.use_existing')) {
            DB::transaction(function () use ($location): void {
                Location::query()->where('is_default', true)->update(['is_default' => false]);
                $location->update(['is_default' => true]);
            });
            app(BackgroundAlertSchedule::class)->sync();
            $this->name = '';
            $this->clearPendingNearbyLocation();
            Dialog::toast(__('ui.locations.using_location', ['location' => $location->name]), 'short');

            if ($this->fullScreenAddLocation) {
                $this->back();
            }

            return;
        }

        if ($label === __('ui.locations.update_location')
            && $this->pendingNearbyLatitude !== null
            && $this->pendingNearbyLongitude !== null) {
            try {
                DB::transaction(function () use ($location): void {
                    $location->forceFill([
                        'name' => $this->pendingNearbyName ?? $location->name,
                        'latitude' => $this->pendingNearbyLatitude,
                        'longitude' => $this->pendingNearbyLongitude,
                    ])->save();

                    $location->weatherSnapshots()->delete();
                    $location->climateAlerts()->update([
                        'last_state' => null,
                        'last_evaluated_at' => null,
                    ]);
                });
            } catch (Throwable $exception) {
                report($exception);
                $this->error = __('ui.locations.update_error');
                $this->showAddLocation = true;
                $this->clearPendingNearbyLocation();

                return;
            }

            app(BackgroundAlertSchedule::class)->sync();
            $this->name = '';
            $this->clearPendingNearbyLocation();
            Dialog::toast(__('ui.locations.updated'), 'short');

            if ($this->fullScreenAddLocation) {
                $this->back();
            }

            return;
        }

        $this->clearPendingNearbyLocation();
    }

    private function clearPendingNearbyLocation(): void
    {
        $this->pendingNearbyLocationId = null;
        $this->pendingNearbyLatitude = null;
        $this->pendingNearbyLongitude = null;
        $this->pendingNearbyName = null;
    }

    private function findNearbyLocation(float $latitude, float $longitude, ?float $accuracy): ?Location
    {
        $radiusMeters = max(self::MINIMUM_DUPLICATE_RADIUS_METERS, max(0.0, $accuracy ?? 0.0));

        return Location::query()
            ->orderByDesc('is_default')
            ->orderBy('sort_order')
            ->orderBy('id')
            ->get()
            ->first(fn (Location $location): bool => $this->distanceInMeters(
                $latitude,
                $longitude,
                (float) $location->latitude,
                (float) $location->longitude,
            ) <= $radiusMeters);
    }

    private function distanceInMeters(
        float $fromLatitude,
        float $fromLongitude,
        float $toLatitude,
        float $toLongitude,
    ): float {
        $earthRadiusMeters = 6_371_000.0;
        $latitudeDelta = deg2rad($toLatitude - $fromLatitude);
        $longitudeDelta = deg2rad($toLongitude - $fromLongitude);
        $fromLatitudeRadians = deg2rad($fromLatitude);
        $toLatitudeRadians = deg2rad($toLatitude);

        $haversine = sin($latitudeDelta / 2) ** 2
            + cos($fromLatitudeRadians) * cos($toLatitudeRadians) * sin($longitudeDelta / 2) ** 2;

        $haversine = max(0.0, min(1.0, $haversine));

        return $earthRadiusMeters * 2 * atan2(sqrt($haversine), sqrt(1 - $haversine));
    }

    public function render(): View
    {
        app(LocalePreferences::class)->apply();

        $locations = Location::query()
            ->orderByDesc('is_default')
            ->orderBy('sort_order')
            ->get();

        return view('native.saved-locations', [
            'locations' => $locations,
            'deleteActions' => $locations->mapWithKeys(fn (Location $location): array => [
                $location->id => [[
                    'method' => "deleteLocation('{$location->id}')",
                    'label' => __('ui.common.delete'),
                    'icon' => 'delete',
                    'ios' => 'trash',
                    'android' => 'delete',
                    'role' => 'destructive',
                ]],
            ])->all(),
        ]);
    }
}
