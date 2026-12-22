package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

import java.io.{ FileOutputStream, OutputStreamWriter, PrintWriter }
import java.nio.charset.StandardCharsets
import java.time.LocalTime
import java.time.format.DateTimeFormatter

// The log of W10Wheel, for development only, never in a release: it can hold the keys pressed. The
// build takes this folder with the system property w10wheel.log given to sbt (sbt --server
// -Dw10wheel.log=debug run, see build.sbt), else src/nolog/scala. The property sets the level (debug,
// info or warn). Written to the file of w10wheel.logFile (appended), or else to stderr.
//
// The methods are inline: off, a message is not even made (some are logged for each event of the
// hooks). Only the level is read at startup: the output is made at the first message (Output).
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

    // Initialized at the first message only (by the JVM, once, for any thread): off, the formatter
    // of java.time is not made at startup
    private object Output {
        val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

        // The file if it can be opened (UTF-8), or else None: stderr, in the encoding of the console
        // (System.err; the paths and the messages of Windows may be in Japanese)
        val file: Option[PrintWriter] =
            Option(System.getProperty("w10wheel.logFile")).map(_.trim).filter(_.nonEmpty).flatMap(path =>
                try {
                    Some(new PrintWriter(new OutputStreamWriter(new FileOutputStream(path, true), StandardCharsets.UTF_8), true))
                }
                catch {
                    case e: Exception =>
                        System.err.println(s"W10Wheel: cannot open the log file: $e")
                        None
                }
            )
    }

    // From any thread (the hook thread, the Swing thread...): one line at a time
    private[hooktest] def write(level: String, msg: String): Unit = {
        val line = s"${LocalTime.now.format(Output.TIME)} [${Thread.currentThread.getName}] $level - $msg"
        Output.synchronized {
            Output.file match {
                case Some(w) => w.println(line)
                case None => System.err.println(line)
            }
        }
    }
}
