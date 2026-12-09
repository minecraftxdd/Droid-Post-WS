// 版本组合：Gradle 8.7 / AGP 8.6.1 / Kotlin 2.1.0
// 说明：文档 4.2 写的 "AGP 8.7.x + Gradle 8.7" 并不匹配（AGP 8.7 要求 Gradle 8.9+）。
// 阶段 0 按官方配对降到 AGP 8.6.1，保持 Gradle 8.7 不变，先保证云端能出包。
plugins {
    id("com.android.application") version "8.6.1" apply false
    id("org.jetbrains.kotlin.android") version "2.1.0" apply false
}
