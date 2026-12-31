package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import com.sun.jna.platform.win32.WinUser.{ MSLLHOOKSTRUCT => HookInfo }
import win32ex.User32Ex._

sealed trait MouseEvent {
    val info: HookInfo
    def name = getClass.getSimpleName

    def isDown = this match {
        case LeftDown(_) | RightDown(_) | MiddleDown(_) | X1Down(_) | X2Down(_) => true
        case _ => false
    }

    def isUp = this match {
        case LeftUp(_) | RightUp(_) | MiddleUp(_) | X1Up(_) | X2Up(_) => true
        case _ => false
    }

    def sameEvent(me2: MouseEvent) = {
        (this, me2) match {
            case (LeftDown(_), LeftDown(_)) | (LeftUp(_), LeftUp(_)) => true
            case (RightDown(_), RightDown(_)) | (RightUp(_), RightUp(_)) => true
            case (MiddleDown(_), MiddleDown(_)) | (MiddleUp(_), MiddleUp(_)) => true
            case (X1Down(_), X1Down(_)) | (X1Up(_), X1Up(_)) => true
            case (X2Down(_), X2Down(_)) | (X2Up(_), X2Up(_)) => true
            case _ => false
        }
    }

    def sameButton(me2: MouseEvent) = {
        (this, me2) match {
            case (LeftDown(_), LeftUp(_)) | (LeftUp(_), LeftDown(_)) => true
            case (RightDown(_), RightUp(_)) | (RightUp(_), RightDown(_)) => true
            case (MiddleDown(_), MiddleUp(_)) | (MiddleUp(_), MiddleDown(_)) => true
            case (X1Down(_), X1Up(_)) | (X1Up(_), X1Down(_)) => true
            case (X2Down(_), X2Up(_)) | (X2Up(_), X2Down(_)) => true
            case _ => false
        }
    }

    // Of the same button, whether each is a down or an up (sameButton: a down and an up only)
    def ofSameButton(me2: MouseEvent): Boolean =
        sameEvent(me2) || sameButton(me2)
}
case class LeftDown (info: HookInfo) extends MouseEvent
case class LeftUp (info: HookInfo) extends MouseEvent
case class RightDown (info: HookInfo) extends MouseEvent
case class RightUp (info: HookInfo) extends MouseEvent
case class MiddleDown (info: HookInfo) extends MouseEvent
case class MiddleUp (info: HookInfo) extends MouseEvent
case class X1Down (info: HookInfo) extends MouseEvent
case class X1Up (info: HookInfo) extends MouseEvent
case class X2Down (info: HookInfo) extends MouseEvent
case class X2Up (info: HookInfo) extends MouseEvent
case class Move (info: HookInfo) extends MouseEvent

case class NonEvent (info: HookInfo) extends MouseEvent
case class Cancel (info: HookInfo) extends MouseEvent

object LeftEvent {
    def unapply(me: MouseEvent) = me match {
        case LeftDown(_) | LeftUp(_) => Some(me.info)
        case _ => None
    }
}

object RightEvent {
    def unapply(me: MouseEvent) = me match {
        case RightDown(_) | RightUp(_) => Some(me.info)
        case _ => None
    }
}

object MiddleEvent {
    def unapply(me: MouseEvent) = me match {
        case MiddleDown(_) | MiddleUp(_) => Some(me.info)
        case _ => None
    }
}

object X1Event {
    def unapply(me: MouseEvent) = me match {
        case X1Down(_) | X1Up(_) => Some(me.info)
        case _ => None
    }
}

object X2Event {
    def unapply(me: MouseEvent) = me match {
        case X2Down(_) | X2Up(_) => Some(me.info)
        case _ => None
    }
}

sealed trait MouseClick {
    val info: HookInfo
    def name = getClass.getSimpleName
}
case class LeftClick (info: HookInfo) extends MouseClick
case class RightClick (info: HookInfo) extends MouseClick
case class MiddleClick (info: HookInfo) extends MouseClick
case class X1Click (info: HookInfo) extends MouseClick
case class X2Click (info: HookInfo) extends MouseClick

enum Trigger {
    case LRTrigger, LeftTrigger, RightTrigger, LX1Trigger, LX2Trigger, RX1Trigger, RX2Trigger
    case MiddleTrigger, X1Trigger, X2Trigger
    case LeftDragTrigger, RightDragTrigger, MiddleDragTrigger, X1DragTrigger, X2DragTrigger
    case NoneTrigger

    def name: String = toString

    def isSingle = this match {
        case MiddleTrigger | X1Trigger | X2Trigger => true
        case _ => false
    }

    // The two buttons of a double trigger (Mouse.buttonOf): those its wait takes
    def pair: Option[(Int, Int)] = this match {
        case LRTrigger | LeftTrigger | RightTrigger => Some((0, 1))
        case LX1Trigger => Some((0, 3))
        case LX2Trigger => Some((0, 4))
        case RX1Trigger => Some((1, 3))
        case RX2Trigger => Some((1, 4))
        case _ => None
    }

    def isDouble = pair.isDefined

    // Whether a down of the button starts the wait of the double trigger: either of its pair, but
    // only the left button for the Left trigger and the right one for the Right trigger
    def startsWait(button: Int): Boolean = (this, pair) match {
        case (LeftTrigger, _) => button == 0
        case (RightTrigger, _) => button == 1
        case (_, Some((a, b))) => button == a || button == b
        case (_, None) => false
    }

    def isDrag = this match {
        case LeftDragTrigger | RightDragTrigger | MiddleDragTrigger | X1DragTrigger | X2DragTrigger => true
        case _ => false
    }

    def isNone = (this == NoneTrigger)
}
export Trigger.{ LRTrigger, LeftTrigger, RightTrigger, LX1Trigger, LX2Trigger, RX1Trigger, RX2Trigger,
                 MiddleTrigger, X1Trigger, X2Trigger, LeftDragTrigger, RightDragTrigger, MiddleDragTrigger,
                 X1DragTrigger, X2DragTrigger, NoneTrigger }

object Mouse {
    // The X button of WM_XBUTTONDOWN and WM_XBUTTONUP (3: X1, 4: X2, as buttonOf), in the high word of
    // mouseData. None for another value (no button W10Wheel knows): the event is passed as it is.
    def xButtonOf(mouseData: Int): Option[Int] = mouseData >>> 16 match {
        case XBUTTON1 => Some(3)
        case XBUTTON2 => Some(4)
        case _ => None
    }

    // The button of an event (0: left, 1: right, 2: middle, 3: X1, 4: X2), as the records by button
    // are indexed (Windows, Context.LastFlags, EventHandler)
    def buttonOf(me: MouseEvent): Int = me match {
        case LeftEvent(_) => 0
        case RightEvent(_) => 1
        case MiddleEvent(_) => 2
        case X1Event(_) => 3
        case X2Event(_) => 4
        case _ => throw new IllegalArgumentException(s"Not a button event: ${me.name}")
    }

    // The click of the button of an event, at its point
    def clickOf(me: MouseEvent): MouseClick = me match {
        case LeftEvent(info) => LeftClick(info)
        case RightEvent(info) => RightClick(info)
        case MiddleEvent(info) => MiddleClick(info)
        case X1Event(info) => X1Click(info)
        case X2Event(info) => X2Click(info)
        case _ => throw new IllegalArgumentException(s"Not a button event: ${me.name}")
    }

    def getTrigger(me: MouseEvent): Trigger = me match {
        case LeftEvent(_) => LeftTrigger
        case RightEvent(_) => RightTrigger
        case MiddleEvent(_) => MiddleTrigger
        case X1Event(_) => X1Trigger
        case X2Event(_) => X2Trigger
        case _ => throw new IllegalArgumentException(s"Not a button event: ${me.name}")
    }

    // A trigger by its stored name (its case: LRTrigger) or its short name (DataID: LR, the stored
    // name without "Trigger"), as the settings file has it
    def getTrigger(s: String): Trigger =
        Trigger.values.find(t => t.name == s || t.name == s + "Trigger")
            .getOrElse(throw new IllegalArgumentException(s"Not a trigger: $s"))

    def samePoint(me1: MouseEvent, me2: MouseEvent) =
        (me1.info.pt.x == me2.info.pt.x) && (me1.info.pt.y == me2.info.pt.y)
}