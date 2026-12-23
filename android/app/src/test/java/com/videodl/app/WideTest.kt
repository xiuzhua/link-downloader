package com.videodl.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 多宽算宽屏 */
class WideTest {
    @Test
    fun from() {
        assertFalse("手机竖着", Wide.isWide(392))
        assertFalse("合上的折叠屏", Wide.isWide(420))
        assertTrue("展开的折叠屏", Wide.isWide(700))
        assertTrue("平板", Wide.isWide(800))
    }
}
