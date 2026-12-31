import java.nio.charset.StandardCharsets
import java.nio.file.Files

val stageJpackageInput = taskKey[File]("Stage application JAR and runtime dependencies for jpackage")
val logOptions = settingKey[Seq[String]]("The w10wheel.* system properties given to sbt, as options of the forked run")

// The E2E test build (sbt -DW10WheelE2E=true, see dist/build-e2e.ps1), never a release: src/e2e/scala
// instead of src/release/scala (E2E.isInput), and the jpackage input in target/jpackage-e2e: not in
// target/jpackage, which build-portable-zip.ps1 empties first and packages (so not an older one
// when sbt takes it from JAVA_OPTS or SBT_OPTS). A name of its own, not one that other tools may
// set. A build without it compiles the release source again.
val e2e = sys.props.get("W10WheelE2E").contains("true")

// With the log (sbt --server -Dw10wheel.log=debug run: a server already running would not get the
// property), for development only: src/log/scala instead of src/nolog/scala (Logger). The log can
// hold the keys pressed, so a release has none: stageJpackageInput stops with it.
val withLog = sys.props.get("w10wheel.log").map(_.trim.toLowerCase(java.util.Locale.ROOT)).exists(l => l.nonEmpty && l != "off")

lazy val root = (project in file("."))
  .settings(
    name := "W10Wheel",
    version := "2.25.0",
    scalaVersion := "3.9.0",
    Compile / compileOrder := CompileOrder.JavaThenScala,
    scalacOptions ++= Seq("-java-output-version", "25", "-deprecation", "-feature", "-unchecked"),
    javacOptions ++= Seq("--release", "25"),
    Compile / compile / javacOptions += "-Xlint:all",
    Compile / mainClass := Some("hooktest.W10Wheel"),
    Compile / unmanagedSourceDirectories += baseDirectory.value / "src" / (if (e2e) "e2e" else "release") / "scala",
    Compile / unmanagedSourceDirectories += baseDirectory.value / "src" / (if (withLog) "log" else "nolog") / "scala",
    run / fork := true,
    run / javaOptions += "--enable-native-access=ALL-UNNAMED",
    // The log options given to sbt (sbt --server -Dw10wheel.log=debug run) are passed to the forked run.
    // Read by a setting, not in the task: sbt caches the tasks, and a system property read in one is
    // not an input of its cache (the options of an earlier run would be used).
    logOptions := sys.props.toSeq.collect { case (k, v) if k.startsWith("w10wheel.") => s"-D$k=$v" }.sorted,
    run / javaOptions ++= logOptions.value,
    libraryDependencies ++= Seq(
      "net.java.dev.jna" % "jna" % "5.19.1",
      "net.java.dev.jna" % "jna-platform" % "5.19.1",
      // Swing look and feel (light and dark themes, Windows 11 style)
      "com.formdev" % "flatlaf" % "3.8",
      "com.google.code.gson" % "gson" % "2.13.1",
      "org.scalameta" %% "munit" % "1.2.1" % Test
    ),
    // The tests call the hook procedures with the calls to Windows replaced (Host): the handlers'
    // state is in objects, one of each, so the tests run one at a time, in a JVM of their own
    Test / fork := true,
    Test / parallelExecution := false,
    // The lazy vals of Scala 3 call sun.misc.Unsafe: allowed, without the JDK 25 warning
    Test / javaOptions ++= Seq("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow"),
    stageJpackageInput := Def.uncached {
      if (withLog) sys.error("A build with the log is not packaged: run sbt without -Dw10wheel.log (also in JAVA_OPTS, SBT_OPTS and .jvmopts)")
      val conv = fileConverter.value
      val jpackageDir = baseDirectory.value / "target" / (if (e2e) "jpackage-e2e" else "jpackage")
      val inputDir = jpackageDir / "input"
      IO.delete(inputDir)
      IO.createDirectory(inputDir)

      val mainJarFile = conv.toPath((Compile / packageBin).value).toFile
      IO.copyFile(mainJarFile, inputDir / mainJarFile.getName)

      (Runtime / dependencyClasspath).value.foreach { entry =>
        val file = conv.toPath(entry.data).toFile
        if (file.isFile && file.getName.endsWith(".jar")) {
          IO.copyFile(file, inputDir / file.getName)
        }
      }

      Files.writeString((jpackageDir / "main-jar.txt").toPath, mainJarFile.getName, StandardCharsets.UTF_8)
      Files.writeString((jpackageDir / "version.txt").toPath, version.value, StandardCharsets.UTF_8)
      inputDir
    }
  )
