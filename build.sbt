ThisBuild / scalaVersion := "3.9.0"
ThisBuild / organization := "com.github.kmizu"

val generateGrammar = taskKey[Seq[File]]("Generate YAPP's grammar parser with JavaCC")
val generateBenchmarks = taskKey[Seq[File]]("Generate Java parsers for the benchmark grammars")

def runGenerator(classpath: Seq[File], mainClass: String, args: Seq[String], directory: File): Unit = {
  val options = ForkOptions().withWorkingDirectory(Some(directory))
  val exitCode = Fork.java(options, Seq("-cp", Path.makeString(classpath), mainClass) ++ args)
  if (exitCode != 0) sys.error(s"$mainClass exited with status $exitCode")
}

lazy val root = project.in(file(".")).settings(
  name := "yapp",
  libraryDependencies ++= Seq(
    "net.java.dev.javacc" % "javacc" % "7.0.13" % Provided,
    "junit" % "junit" % "4.13.2" % Test,
    "com.github.sbt" % "junit-interface" % "0.13.3" % Test
  ),
  generateGrammar := Def.uncached {
    val grammar = baseDirectory.value / "grammar" / "YappParser.jj"
    val output = (Compile / sourceManaged).value / "com" / "github" / "kmizu" / "yapp" / "parser"
    val converter = fileConverter.value
    val classpath = (Compile / dependencyClasspath).value.map(entry => converter.toPath(entry.data).toFile)
    IO.createDirectory(output)
    runGenerator(
      classpath, "org.javacc.parser.Main",
      Seq("-UNICODE_INPUT=true", "-JAVA_UNICODE_ESCAPE=true",
        s"-OUTPUT_DIRECTORY=$output", grammar.getAbsolutePath),
      baseDirectory.value
    )
    (output * "*.java").get()
  },
  Compile / sourceGenerators += generateGrammar.taskValue,
  Compile / mainClass := Some("com.github.kmizu.yapp.tools.YappMain"),
  console / initialCommands += "import com.github.kmizu.yapp.*",
  Compile / doc / scalacOptions ++= Seq(
    "-sourceroot", baseDirectory.value.getAbsolutePath,
    "-source-links:github://kmizu/yapp/master"
  ),
  homepage := Some(uri("https://github.com/kmizu/yapp")),
  licenses := Seq("The MIT License" -> uri("https://opensource.org/license/mit")),
  scmInfo := Some(ScmInfo(uri("https://github.com/kmizu/yapp"), "scm:git:git@github.com:kmizu/yapp.git")),
  developers := List(Developer("kmizu", "Kota Mizushima", "", uri("https://github.com/kmizu"))),
  publishTo := {
    if (isSnapshot.value)
      Some("central-snapshots" at "https://central.sonatype.com/repository/maven-snapshots/")
    else localStaging.value
  }
)

lazy val benchmark = project.in(file("benchmark")).dependsOn(root).settings(
  name := "yapp_benchmark",
  generateBenchmarks := Def.uncached {
    val directory = baseDirectory.value
    val grammarDirectory = directory / "grammar"
    val packageName = "com.github.kmizu.yapp.benchmark.parser"
    val output = (Compile / sourceManaged).value / packageName.replace('.', '/')
    val converter = (root / fileConverter).value
    val classpath = (root / Compile / fullClasspath).value.map(entry => converter.toPath(entry.data).toFile)
    val parsers = Seq("JavaRecognizer", "XMLParser", "JSONParser", "ESLLParser")
    val variants = Seq(
      ("", "", Seq.empty[String]),
      ("", "AC", Seq("--pre", "AC", "--ac", "--ACfirst", "-1", "--ACfollow")),
      ("", "Prefix", Seq("--pre", "Prefix", "--auto-cut-prefix")),
      ("", "LLStar", Seq("--pre", "LLStar", "--auto-cut-llstar")),
      ("", "Failure", Seq("--pre", "Failure", "--auto-cut-failure")),
      ("Optimized", "Optimized", Seq.empty[String])
    )

    IO.createDirectory(output)
    for {
      parser <- parsers
      (inputPrefix, outputPrefix, flags) <- variants
    } yield {
      val input = grammarDirectory / s"$inputPrefix$parser.ypp"
      val generated = output / s"$outputPrefix$parser.java"
      IO.delete(generated)
      runGenerator(classpath, "com.github.kmizu.yapp.tools.YappMain",
        Seq("--package", packageName) ++ flags ++ Seq(input.getAbsolutePath, output.getAbsolutePath),
        directory)
      if (!generated.isFile) sys.error(s"YAPP did not generate $generated")
      generated
    }
  },
  Compile / sourceGenerators += generateBenchmarks.taskValue
)
