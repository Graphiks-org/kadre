@file:OptIn(org.graphiks.kffi.objc.PlatformAvailability::class)

package org.graphiks.kadre.appkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.graphiks.kffi.objc.NSWindowCollectionBehavior
import org.graphiks.kffi.objc.NSWindowStyleMask

/**
 * The style mask is arithmetic on AppKit's constants, so it is checked here rather than through a
 * forked AppKit process: the defect being guarded against is a lost bit, not a window that wears it.
 */
class AppKitStyleMaskTest {
    @Test
    fun aBorderlessWindowKeepsItsResizableBit() {
        val mask = styleMaskFor(decorations = false, resizable = true)

        assertTrue(mask.contains(NSWindowStyleMask.NSWindowStyleMaskResizable))
        assertFalse(mask.contains(NSWindowStyleMask.NSWindowStyleMaskTitled))
        assertFalse(mask.contains(NSWindowStyleMask.NSWindowStyleMaskClosable))
        assertFalse(mask.contains(NSWindowStyleMask.NSWindowStyleMaskMiniaturizable))
    }

    @Test
    fun aDecoratedResizableWindowCarriesTheTitleBarAndTheResizeBit() {
        val mask = styleMaskFor(decorations = true, resizable = true)

        assertTrue(mask.contains(NSWindowStyleMask.NSWindowStyleMaskTitled))
        assertTrue(mask.contains(NSWindowStyleMask.NSWindowStyleMaskClosable))
        assertTrue(mask.contains(NSWindowStyleMask.NSWindowStyleMaskMiniaturizable))
        assertTrue(mask.contains(NSWindowStyleMask.NSWindowStyleMaskResizable))
    }

    @Test
    fun aDecoratedFixedSizeWindowHasNoResizeBit() {
        val mask = styleMaskFor(decorations = true, resizable = false)

        assertTrue(mask.contains(NSWindowStyleMask.NSWindowStyleMaskTitled))
        assertFalse(mask.contains(NSWindowStyleMask.NSWindowStyleMaskResizable))
    }

    @Test
    fun withoutDecorationsAndWithoutResizingTheMaskIsBorderless() {
        assertEquals(
            NSWindowStyleMask.NSWindowStyleMaskBorderless,
            styleMaskFor(decorations = false, resizable = false),
        )
    }

    @Test
    fun resizableAddsFullScreenPrimaryWithoutDroppingOtherCollectionBits() {
        val other = NSWindowCollectionBehavior.NSWindowCollectionBehaviorCanJoinAllSpaces.rawValue
        val primary = NSWindowCollectionBehavior.NSWindowCollectionBehaviorFullScreenPrimary.rawValue

        val result = collectionBehaviorFor(NSWindowCollectionBehavior(other), resizable = true)

        assertEquals(other or primary, result.rawValue)
    }

    @Test
    fun fixedSizeClearsOnlyFullScreenPrimary() {
        val other = NSWindowCollectionBehavior.NSWindowCollectionBehaviorCanJoinAllSpaces.rawValue
        val primary = NSWindowCollectionBehavior.NSWindowCollectionBehaviorFullScreenPrimary.rawValue
        val auxiliary = NSWindowCollectionBehavior.NSWindowCollectionBehaviorFullScreenAuxiliary.rawValue

        val result = collectionBehaviorFor(
            NSWindowCollectionBehavior(other or primary or auxiliary),
            resizable = false,
        )

        assertEquals(other or auxiliary, result.rawValue)
    }
}
