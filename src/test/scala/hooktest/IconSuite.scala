package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The icons as images (Admin.iconToImage, also of the excluded programs): at their own size, and
// transparent by their mask when they have no alpha (an older icon of 24 bits)

import com.sun.jna.{ Native, Pointer }
import com.sun.jna.platform.win32.{ GDI32, User32, WinGDI }
import com.sun.jna.platform.win32.WinDef.{ HBITMAP, HICON }
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary

class IconSuite extends munit.FunSuite {
    private trait Gdi extends StdCallLibrary {
        def CreateBitmap(width: Int, height: Int, planes: Int, bitCount: Int, bits: Array[Byte]): HBITMAP
    }
    private trait Usr extends StdCallLibrary {
        def CreateIconIndirect(info: WinGDI.ICONINFO): HICON
    }
    private val gdi = Native.load("gdi32", classOf[Gdi])
    private val usr = Native.load("user32", classOf[Usr])

    private val SIZE = 20

    // An icon of SIZE x SIZE: its color pixels (ARGB), and its mask set (transparent) on the left half
    private def withIcon(color: Int)(f: HICON => Unit): Unit = {
        val bmi = new WinGDI.BITMAPINFO()
        bmi.bmiHeader.biSize = bmi.bmiHeader.size()
        bmi.bmiHeader.biWidth = SIZE
        bmi.bmiHeader.biHeight = -SIZE
        bmi.bmiHeader.biPlanes = 1
        bmi.bmiHeader.biBitCount = 32
        bmi.bmiHeader.biCompression = WinGDI.BI_RGB
        val bits = new PointerByReference
        val hbmColor = GDI32.INSTANCE.CreateDIBSection(null, bmi, WinGDI.DIB_RGB_COLORS, bits, null, 0)
        bits.getValue.write(0, Array.fill(SIZE * SIZE)(color), 0, SIZE * SIZE)
        // A monochrome bitmap: rows of 16 bits words (20 bits: 4 bytes), 1 on the 10 pixels at the left
        val row = Array[Byte](0xFF.toByte, 0xC0.toByte, 0, 0)
        val hbmMask = gdi.CreateBitmap(SIZE, SIZE, 1, 1, Array.fill(SIZE)(row).flatten)
        val ii = new WinGDI.ICONINFO()
        ii.fIcon = true
        ii.hbmColor = hbmColor
        ii.hbmMask = hbmMask
        val icon = usr.CreateIconIndirect(ii)
        GDI32.INSTANCE.DeleteObject(hbmColor)
        GDI32.INSTANCE.DeleteObject(hbmMask)
        assert(icon != null)
        try f(icon)
        finally User32.INSTANCE.DestroyIcon(icon)
    }

    test("an icon of no alpha is transparent where its mask is set, at its own size") {
        withIcon(0x00FF0000) { icon =>
            val img = Admin.iconToImage(icon).get
            assertEquals((img.getWidth, img.getHeight), (SIZE, SIZE))
            assertEquals(img.getRGB(2, 5) >>> 24, 0)
            assertEquals(img.getRGB(15, 5), 0xFFFF0000)
        }
    }

    test("the shield of UAC is read at the size asked") {
        val img = Admin.shieldImage(32).get
        assertEquals((img.getWidth, img.getHeight), (32, 32))
        assert(img.getRGB(16, 16) >>> 24 != 0)
    }

    test("an icon with alpha keeps it, its mask ignored") {
        withIcon(0x80008000) { icon =>
            val img = Admin.iconToImage(icon).get
            assertEquals(img.getRGB(2, 5), 0x80008000)
            assertEquals(img.getRGB(15, 5), 0x80008000)
        }
    }
}
