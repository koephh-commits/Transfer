# Third-party notices

Transfer is licensed under the [GPL-3.0-or-later](LICENSE). It uses the following third-party components, each under
its own license. Check each project for the exact terms; this list is a summary, not legal advice. Apache-2.0 code can
be combined with GPL version 3 code, which is why the app as a whole can be distributed under GPL-3.0-or-later.

## Libraries bundled in the APK

| Component | License | Notes |
|---|---|---|
| [ZXing](https://github.com/zxing/zxing) core 3.3.0 | Apache-2.0 | Creates the QR code that the receiver scans. |
| [ZXing Android Embedded](https://github.com/journeyapps/zxing-android-embedded) 4.3.0 | Apache-2.0 | The camera scanner screen, added without its transitive dependencies. |
| AndroidX (core-ktx, core-splashscreen, appcompat, activity-compose, documentfile) | Apache-2.0 | |
| Jetpack Compose (ui, foundation, material3, material-icons-extended) | Apache-2.0 | |
| [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) 1.9.0 and the Kotlin standard library | Apache-2.0 | |

## Test-only tools (not shipped in the APK)

JUnit 4.13.2 (EPL-1.0) is used by the unit tests under `app/src/test` only.

## Icons

The interface icons come from the Material icon set (Apache-2.0) through `material-icons-extended`. The WhatsApp glyph
(`ic_whatsapp`) is only used for the contact link in the About screen; WhatsApp is a trademark of its owner.

## Trademarks

Android is a trademark of Google LLC. QR Code is a registered trademark of DENSO WAVE INCORPORATED. Transfer is not
affiliated with or endorsed by them.
