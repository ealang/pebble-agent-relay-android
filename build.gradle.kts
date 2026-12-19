plugins {
    // AGP 9 ships built-in Kotlin, so there is no separate kotlin.android
    // plugin.
    id("com.android.application") version "9.4.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20" apply false
}
