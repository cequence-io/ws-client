import sbt.Keys._
import sbt._

/**
 * Scala 3.2.2, the last release of the 3.2 line, cannot read the class files of a newer JDK's
 * own library: on JDK 27 it stops at `java.base` classes ("class file
 * /modules/java.base/java/util/concurrent/TimeUnit.class is broken ... bad constant pool
 * index: 0"). With `-release:11` it reads the JDK 11 API signatures (`ct.sym`) instead, and
 * emits Java 11 bytecode.
 *
 * The flag is added only when the build runs on a JDK newer than 17, so a build on JDK 17 (CI,
 * releases) is unchanged: there the 3.2-line `_3` artifacts keep scalac's default target.
 */
object Scala32OnNewerJdk extends AutoPlugin {

  override def trigger = allRequirements
  override def requires = plugins.JvmPlugin

  private val buildJdk: Int = {
    val spec = sys.props.getOrElse("java.specification.version", "17")
    // "1.8" on Java 8, "17" from Java 9 on
    if (spec.startsWith("1.")) spec.stripPrefix("1.").toInt else spec.toInt
  }

  override def projectSettings: Seq[Setting[_]] = Seq(
    scalacOptions ++= {
      if (scalaVersion.value.startsWith("3.2.") && buildJdk > 17) Seq("-release:11") else Nil
    }
  )
}
