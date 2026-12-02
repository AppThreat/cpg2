name := "cpg2-schema"

libraryDependencies += "io.shiftleft" %% "overflowdb-codegen" % Versions.overflowdbCodegen

lazy val generatedSrcDir =
    settingKey[File]("root for generated sources - we want to check those in")
enablePlugins(OdbCodegenSbtPlugin)
generateDomainClasses / classWithSchema := "io.shiftleft.codepropertygraph.schema.CpgSchema$"
generateDomainClasses / fieldName       := "instance"
generateDomainClasses / outputDir       := (Projects.domainClasses / generatedSrcDir).value

Compile / generateDomainClasses := Def.uncached {
    val originalResult = (Compile / generateDomainClasses).value
    val r              = (Compile / run / runner).value
    val converter      = fileConverter.value
    val cp             = (Compile / fullClasspath).value.map(entry => converter.toPath(entry.data))
    r.run(
      "io.shiftleft.codepropertygraph.schema.Codegen",
      cp,
      Seq(originalResult.getPath, "--only-hash"),
      streams.value.log
    ).get
    originalResult
}

val generateProtobuf = taskKey[File]("generate protobuf definitions: cpg.proto")
generateProtobuf := Def.uncached(Def.taskDyn {
    val outputRoot       = target.value / "protos"
    val outputFile       = outputRoot / "cpg.proto"
    val currentSchemaMd5 = FileUtils.md5(sourceDirectory.value, file("schema/build.sbt"))

    if outputRoot.exists && lastSchemaMd5 == Some(currentSchemaMd5) then
        Def.task {
            // inputs did not change, don't regenerate
            outputFile
        }
    else
        Def.task {
            FileUtils.deleteRecursively(outputRoot)
            val invoked =
                (Compile / runMain).toTask(
                  s" io.shiftleft.codepropertygraph.schema.Protogen $outputRoot"
                ).value
            lastSchemaMd5(currentSchemaMd5)
            outputFile
        }
}.value)

lazy val schemaMd5File                 = file("target/schema-src.md5")
def lastSchemaMd5: Option[String]      = scala.util.Try(IO.read(schemaMd5File)).toOption
def lastSchemaMd5(value: String): Unit = IO.write(schemaMd5File, value)

githubOwner      := "appthreat"
githubRepository := "cpg2"
credentials +=
    Credentials(
      "GitHub Package Registry",
      "maven.pkg.github.com",
      "appthreat",
      sys.env.getOrElse("GITHUB_TOKEN", "N/A")
    )
