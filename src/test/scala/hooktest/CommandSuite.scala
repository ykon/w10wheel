package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The commands as the window of the commands reads them (W10Message: the protocol shared with
// W10Wheel.NET and W10Wheel.rs). Only the decoding: no window is made, and none is sent to (the
// sender finds every W10Wheel running, the user's included).

import java.nio.charset.StandardCharsets

import com.sun.jna.{ Memory, Pointer }
import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.platform.win32.WinUser.COPYDATASTRUCT

import W10Message.Command

class CommandSuite extends munit.FunSuite {
    private def decode(wParam: Long, lParam: Long = 0L): Option[Command] =
        W10Message.decode(wParam, lParam)

    test("the values of the commands are those of the protocol") {
        assertEquals(W10Message.W10_MESSAGE_EXIT, 0x0FC8C5BC)
        assertEquals(W10Message.W10_MESSAGE_PAUSE, 0x0FC8C5BD)
        assertEquals(W10Message.W10_MESSAGE_RELOAD_PROP, 0x0FC8C5BE)
        assertEquals(W10Message.W10_MESSAGE_INIT_STATE, 0x0FC8C5BF)
        assertEquals(W10Message.W10_MESSAGE_LOAD_PROP, 0x0FC8C5C0)
        assertEquals(W10Message.W10_MESSAGE_PAUSE_TOGGLE, 0x0FC8C5C1)
    }

    // The windows of the commands are made and found under it (only found here, none made)
    test("the parent of the message-only windows is HWND_MESSAGE as Windows reads it, on 64 bits too") {
        assertEquals(com.sun.jna.Pointer.nativeValue(W10Message.HWND_MESSAGE.getPointer), -3L)
        val found = com.sun.jna.platform.win32.User32.INSTANCE.FindWindowEx(W10Message.HWND_MESSAGE, null, null, null)
        // None found (the last error set only then): not for ERROR_INVALID_WINDOW_HANDLE
        if (found == null)
            assertNotEquals(com.sun.jna.Native.getLastError(), 1400)
    }

    test("each command is read from its value") {
        assertEquals(decode(0x0FC8C5BCL), Some(Command.Exit))
        assertEquals(decode(0x0FC8C5BDL), Some(Command.Pause(false)))
        assertEquals(decode(0x1FC8C5BDL), Some(Command.Pause(true)))
        assertEquals(decode(0x0FC8C5BEL), Some(Command.ReloadProp))
        assertEquals(decode(0x0FC8C5BFL), Some(Command.InitState))
        assertEquals(decode(0x0FC8C5C1L), Some(Command.PauseToggle))
    }

    test("Pause is on with any of the top 4 bits") {
        for (top <- Seq(0x2L, 0x4L, 0x8L, 0xFL))
            assertEquals(decode((top << 28) | 0x0FC8C5BDL), Some(Command.Pause(true)), s"top: $top")
    }

    test("the other commands are refused with a top bit set") {
        for (value <- Seq(0x0FC8C5BCL, 0x0FC8C5BEL, 0x0FC8C5BFL, 0x0FC8C5C1L); top <- Seq(0x1L, 0x8L, 0xFL))
            assertEquals(decode((top << 28) | value), None, f"value: $value%x, top: $top")
    }

    test("other values and a parameter other than 0 are refused") {
        for (value <- Seq(0L, 0x0FC8C5BBL, 0x0FC8C5C0L, 0x0FC8C5C2L, 0xFFFFFFFFL, -1L, 0x1_0FC8C5BCL))
            assertEquals(decode(value), None, s"value: $value")
        assertEquals(decode(0x0FC8C5BCL, 1L), None)
        assertEquals(decode(0x0FC8C5BDL, -1L), None)
        assertEquals(decode(0x0FC8C5C1L, 1L), None)
    }

    // A COPYDATASTRUCT with bytes at lpData (None: null)
    private def decodeData(dwData: Long, cbData: Int, bytes: Option[Array[Byte]]): Option[String] = {
        val memory = bytes.map { b =>
            val m = new Memory(b.length)
            m.write(0, b, 0, b.length)
            m
        }
        val data = new COPYDATASTRUCT
        data.dwData = new BaseTSD.ULONG_PTR(dwData)
        data.cbData = cbData
        data.lpData = memory.orNull
        data.write()
        try W10Message.decodeLoadProp(Pointer.nativeValue(data.getPointer))
        finally {
            java.lang.ref.Reference.reachabilityFence(data)
            memory.foreach(_.close())
        }
    }

    test("the name of LOAD_PROP is read from the data of WM_COPYDATA") {
        // As it is sent
        def sent(name: String) = W10Message.withLoadPropData(name)(W10Message.decodeLoadProp)
        for (name <- Seq("Game", "a b", "\u30b2\u30fc\u30e0\u7528", "x", "x" * 255))
            assertEquals(sent(name), Some(name))
        for (name <- Seq("", "x" * 256))
            assertEquals(sent(name), None, s"length: ${name.length}")

        // Its bytes: UTF-16LE, only those of cbData
        val game = Some("Gameboy".getBytes(StandardCharsets.UTF_16LE) ++ new Array[Byte](1000))
        val LOAD_PROP = 0x0FC8C5C0L
        assertEquals(decodeData(LOAD_PROP, 8, game), Some("Game"))
        for (number <- Seq(0L, 0x0FC8C5BEL, 0x0FC8C5C1L, 0x1FC8C5C0L, 0x1_0FC8C5C0L, 0xFFFFFFFF_0FC8C5C0L))
            assertEquals(decodeData(number, 8, game), None, s"dwData: $number")
        for (size <- Seq(0, 1, 7, 511, 512, 0x80000008, 0xFFFFFFFE))
            assertEquals(decodeData(LOAD_PROP, size, game), None, s"cbData: $size")
        assertEquals(decodeData(LOAD_PROP, 8, None), None)
        assertEquals(W10Message.decodeLoadProp(0), None)
    }
}
