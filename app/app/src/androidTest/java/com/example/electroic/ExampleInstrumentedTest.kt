/**
 * 模块作用： Android 设备测试入口，验证运行时环境和应用上下文行为。
 * @date 2026.08.05
 * @author lql
 */
package com.example.electroic

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4

import org.junit.Test
import org.junit.runner.RunWith

import org.junit.Assert.*

/**
 * Android 设备测试，在真实设备或模拟器环境中执行。
 *
 * 详细测试说明请参考 Android 官方测试文档。
 */
@RunWith(AndroidJUnit4::class)
class ExampleInstrumentedTest {
    @Test
    fun useAppContext() {
        // 获取待测试应用的上下文，并确认包名与当前应用一致。
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.example.electroic", appContext.packageName)
    }
}
