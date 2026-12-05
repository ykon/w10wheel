package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import com.sun.jna.platform.win32.Win32VK
import com.sun.jna.platform.win32.WinUser.{ KBDLLHOOKSTRUCT => KHookInfo }

sealed trait KeyboardEvent {
    val info: KHookInfo
    
    def vkCode = info.vkCode
    def name = this match {
        case KNonEvent(_) => this.getClass.getSimpleName // no vkCode (info is null)
        case _ => this.getClass.getSimpleName + s" ($vkCode)"
    }
    
    def sameEvent(ke2: KeyboardEvent) = (this, ke2) match {
        case (KeyDown(_), KeyDown(_)) => true
        case (KeyUp(_), KeyUp(_)) => true
        //case (SyskeyDown(_), SyskeyDown(_)) => true
        //case (SyskeyUp(_), SyskeyUp(_)) => true
        case _ => false
    }
    
    def sameKey(ke2: KeyboardEvent) =
        (this.vkCode == ke2.vkCode)
        
    def same(ke2: KeyboardEvent) =
        sameEvent(ke2) && sameKey(ke2)
}
case class KeyDown (info: KHookInfo) extends KeyboardEvent
case class KeyUp (info: KHookInfo) extends KeyboardEvent
//case class SyskeyDown(info: KHookInfo) extends KeyboardEvent
//case class SyskeyUp(info: KHookInfo) extends KeyboardEvent

case class KNonEvent (info: KHookInfo) extends KeyboardEvent

object Keyboard {
    // The keys that can be a trigger, by their names in Windows (Win32VK)
    private val vkCodeMap = Map(DataID.None -> 0) ++ Seq(
        DataID.VK_TAB, DataID.VK_PAUSE, DataID.VK_CAPITAL, DataID.VK_CONVERT, DataID.VK_NONCONVERT,
        DataID.VK_PRIOR, DataID.VK_NEXT, DataID.VK_END, DataID.VK_HOME, DataID.VK_SNAPSHOT,
        DataID.VK_INSERT, DataID.VK_DELETE, DataID.VK_LWIN, DataID.VK_RWIN, DataID.VK_APPS,
        DataID.VK_NUMLOCK, DataID.VK_SCROLL, DataID.VK_LSHIFT, DataID.VK_RSHIFT, DataID.VK_LCONTROL,
        DataID.VK_RCONTROL, DataID.VK_LMENU, DataID.VK_RMENU
    ).map(name => name -> Win32VK.valueOf(name).code)
    
    private val revVKCodeMap = vkCodeMap.map(_.swap)
    
    def getVKCode(name: String) = vkCodeMap(name)
    def getName(vkCode: Int) = revVKCodeMap(vkCode)
}