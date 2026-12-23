package com.videodl.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 认不认得出华为手机、鸿蒙 */
class HuaweiTest {
    @Test
    fun maker() {
        assertTrue(Huawei.maker("HUAWEI", "HUAWEI"))
        assertTrue(Huawei.maker("huawei", null))
        assertFalse("独立以后的荣耀是另一套系统", Huawei.maker("HONOR", "HONOR"))
        assertFalse(Huawei.maker(null, "Xiaomi"))
    }

    @Test
    fun notHarmonyWhenUnknown() = assertFalse("没有那个类就当不是", Huawei.isHarmony)
}
