package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// A release build: no input of a test agent (see src/e2e/scala/hooktest/E2E.scala). The build takes
// this folder, or that one with sbt -DW10WheelE2E=true (build.sbt).
object E2E {
    def isInput(extraInfo: Long): Boolean = false
}
