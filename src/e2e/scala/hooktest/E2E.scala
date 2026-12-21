package hooktest

/*
 * Copyright (c) 2016 Yuki Ono
 * Licensed under the MIT License.
 */

// The E2E test build only (sbt -DW10WheelE2E=true, dist/build-e2e.ps1), never a release: the inputs of the
// test agent (the E2E tests of W10Wheel.NET, run in Windows Sandbox), injected with this marker in
// dwExtraInfo, are taken as physical (injected input is ignored). A release must not have it:
// running as administrator, W10Wheel would then resend the input of any program of a lower
// integrity, which Windows keeps from the windows of administrator. Its top bit is set: no tag of a
// resend has it (Windows.createRandomNumber).
object E2E {
    private val MARKER = 0x80E2E000L

    def isInput(extraInfo: Long): Boolean = extraInfo == MARKER
}
