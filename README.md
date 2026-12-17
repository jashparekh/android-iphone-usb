# android-iphone-usb

An Android library that talks to an iPhone or iPad over a USB cable. No root, no computer and no native code.

It does on Android what `usbmuxd` and `libimobiledevice` do on a computer: it opens the USB link, handles the Trust
prompt, starts an encrypted session and connects to services on the iPhone.

## Use

The Android device must support USB host mode (Android 8 or later). Get Android's USB permission for the iPhone first,
with `UsbManager.requestPermission`. Every call blocks, so run it off the main thread.

```kotlin
val device = Iphone.devices(usbManager).first()

Iphone.open(usbManager, device).use { iphone ->
    iphone.trusted(store, onWaiting = { step -> show(step) }) { session ->
        val model = session.value("ProductType")
        val level = session.value("BatteryCurrentCapacity", "com.apple.mobile.battery")
        val cycles = session.registryEntry("AppleSmartBattery")["CycleCount"]

        // Any other service on the iPhone, by name.
        session.service("com.apple.mobile.diagnostics_relay") { service ->
            service.exchange(mapOf("Request" to "IORegistry", "EntryClass" to "AppleSmartBattery"))
        }
    }
}
```

`store` is your `PairRecordStore`. It keeps one record per iPhone, so each iPhone asks for Trust only once. A record
holds a private key that gives access to that iPhone: **store it encrypted**.

The library uses Bouncy Castle, whose jars share some file names. If your app fails to package, exclude them as
[the sample](sample/build.gradle.kts) does.

[`sample`](sample) is a small app that reads a few values from an iPhone.

## Status

Early. The API will change.

- The tests run against a simulated iPhone. It was written from the same notes as the library, so it cannot prove how a
  real one behaves.
- It has been tried on one pair of devices: a Pixel 8 Pro (Android 17) reading an iPhone 15 (iOS 27). Pairing, repeat
  reads without a new Trust prompt, and nine minutes of continuous reads worked.
- Pulling the cable during a read is only tested against the simulated iPhone.
- iPads and other iPhone models are untested.
- Services that need iOS 17's newer tunnel are not supported.

`service` can reach services that change or erase the iPhone. The library has no calls for that itself.

## Build

```
./gradlew :library:testDebugUnitTest :library:assembleRelease :sample:assembleDebug
```

## Credits

The USB protocol was written with [webmuxd](https://github.com/hack-different/webmuxd) (MIT) as the reference, and
pairing follows [idevice](https://github.com/jkcoxson/idevice) (MIT). No code comes from the GPL `usbmuxd`.

MIT licensed. Not connected with Apple.
