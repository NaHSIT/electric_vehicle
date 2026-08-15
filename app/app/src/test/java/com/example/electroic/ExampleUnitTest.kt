/**
 * 模块作用： JVM 单元测试入口，验证不依赖 Android 框架的业务逻辑。
 * @date 2026.08.05
 * @author lql
 */
package com.example.electroic

import org.junit.Test

import org.junit.Assert.*

/**
 * 示例本地单元测试，在开发机 JVM 环境中执行，不依赖 Android 设备。
 *
 * 详细测试说明请参考 Android 官方测试文档。
 */
class ExampleUnitTest {
    @Test
    fun addition_isCorrect() {
        assertEquals(4, 2 + 2)
    }
}
