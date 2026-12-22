package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// A build without the log, as every release is: the log can hold the keys pressed. The methods are
// inline: the calls are left out by the compiler, with their messages (as Debug.WriteLine in a
// release build of W10Wheel.NET). The one with the log is in src/log/scala (sbt --server
// -Dw10wheel.log=debug run, see build.sbt).
final class Logger private () {
    inline def debug(inline msg: String): Unit = ()
    inline def info(inline msg: String): Unit = ()
    inline def warn(inline msg: String): Unit = ()
}

object Logger {
    private val logger = new Logger()

    def getLogger(): Logger =
        logger
}
