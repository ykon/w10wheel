package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.io.{ FileOutputStream, OutputStreamWriter, PrintWriter }
import java.nio.charset.StandardCharsets
import java.time.LocalTime
import java.time.format.DateTimeFormatter

// The log of W10Wheel: off unless the system property w10wheel.log sets a level (debug, info or
// warn). Written to the file of w10wheel.logFile (appended), or else to stderr (sbt run). For the
// distribution, the options are added to app\W10Wheel.cfg ([JavaOptions]), e.g.
//   java-options=-Dw10wheel.log=debug
//   java-options=-Dw10wheel.logFile=$ROOTDIR\W10Wheel.log
//
// The methods are inline: off, a message is not even made (some are logged for each event of the
// hooks). Only this object is loaded at startup: the writer is made at the first message.
final class Logger private (level: Int) {
    val isDebugEnabled: Boolean = level <= Logger.DEBUG
    val isInfoEnabled: Boolean = level <= Logger.INFO
    val isWarnEnabled: Boolean = level <= Logger.WARN

    inline def debug(inline msg: String): Unit =
        if (isDebugEnabled) Logger.write("DEBUG", msg)

    inline def info(inline msg: String): Unit =
        if (isInfoEnabled) Logger.write("INFO ", msg)

    inline def warn(inline msg: String): Unit =
        if (isWarnEnabled) Logger.write("WARN ", msg)
}

object Logger {
    private val DEBUG = 0
    private val INFO = 1
    private val WARN = 2
    private val OFF = 3

    private def readLevel(): Int = {
        Option(System.getProperty("w10wheel.log")).map(_.trim.toLowerCase(java.util.Locale.ROOT)) match {
            case None | Some("") | Some("off") => OFF
            case Some("debug") => DEBUG
            case Some("info") => INFO
            case Some("warn") => WARN
            case Some(other) =>
                System.err.println(s"W10Wheel: unknown log level '$other' (debug, info, warn or off): debug")
                DEBUG
        }
    }

    // Not Context.PROGRAM_NAME: the first object to get the logger (e.g. Theme) would initialize
    // Context, which gets the logger while it is being made
    private val logger = new Logger(readLevel())

    def getLogger(): Logger =
        logger

    private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    // The file if it can be opened, or else stderr (the error is written there)
    private lazy val out: PrintWriter = {
        Option(System.getProperty("w10wheel.logFile")).filter(_.trim.nonEmpty) match {
            case Some(path) =>
                try {
                    new PrintWriter(new OutputStreamWriter(new FileOutputStream(path, true), StandardCharsets.UTF_8), true)
                }
                catch {
                    case e: Exception =>
                        System.err.println(s"W10Wheel: cannot open the log file: $e")
                        new PrintWriter(System.err, true)
                }
            case None => new PrintWriter(System.err, true)
        }
    }

    // From any thread (the hook thread, the Swing thread...): one line at a time
    private[hooktest] def write(level: String, msg: String): Unit = {
        val line = s"${LocalTime.now.format(TIME)} [${Thread.currentThread.getName}] $level - $msg"
        synchronized {
            out.println(line)
        }
    }
}
