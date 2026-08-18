package notebook.server

class DepWarningsSuite extends munit.FunSuite:

  override def munitTimeout = scala.concurrent.duration.Duration(120, "s")

  test("version comparison"):
    assert(DepWarnings.isNewer("2.13.0", "2.12.0"))
    assert(DepWarnings.isNewer("2.13.0", "2.9.9"))
    assert(!DepWarnings.isNewer("2.13.0", "2.13.0"))
    assert(!DepWarnings.isNewer("2.12.0", "2.13.0"))
    assert(!DepWarnings.isNewer("2.13.0", "0.1.6-SNAPSHOT")) // pre-release pins left alone
    assert(DepWarnings.isNewer("10.0.0", "9.9.9"))

  test("semantic version ordering"):
    import VersionOrder.compare
    assert(compare("2.10.0", "2.9.1") > 0) // numeric, not lexicographic
    assert(compare("1.0.0", "1.0.0-RC2") > 0) // release beats pre-release
    assert(compare("1.0.0-RC2", "1.0.0-RC1") > 0)
    assert(compare("1.0.0-RC10", "1.0.0-RC9") > 0) // numeric suffix segments
    assert(compare("1.0.0-M2", "1.0.0-RC1") < 0) // milestone before RC
    assert(compare("1.0.0-RC1", "1.0.1-M1") < 0)
    assert(compare("1.0", "1.0.0") == 0) // padded cores
    assert(compare("0.1.6-SNAPSHOT", "0.1.5") > 0)
    val versions = Vector("1.0.0-RC10", "0.9.9", "1.0.0", "1.0.0-M3", "1.0.0-RC2", "1.0.0-RC9")
    assertEquals(
      versions.sorted(using VersionOrder.ordering.reverse),
      Vector("1.0.0", "1.0.0-RC10", "1.0.0-RC9", "1.0.0-RC2", "1.0.0-M3", "0.9.9")
    )

  test("outdated coordinate gets a warning with exact offsets"):
    val source = "//> using dep org.typelevel::cats-core::2.9.0\nval x = 1"
    val diags = DepWarnings.check(source, "3.8.4")
    assert(diags.nonEmpty, diags)
    val d = diags.head
    assertEquals(d.severity, "warning")
    assert(d.message.contains("outdated"), d.message)
    assertEquals(source.substring(d.from, d.to), "org.typelevel::cats-core::2.9.0")

  test("up-to-date and non-dep directives produce no warnings"):
    val latest = DepResolver.latestVersion("org.typelevel", "cats-core", crossed = true, "3.8.4")
    assume(latest.isDefined, "network unavailable")
    val source = s"//> using dep org.typelevel::cats-core::${latest.get}\n//> using scala 3.8.4"
    assertEquals(DepWarnings.check(source, "3.8.4"), Vector.empty)

  test("dependency completion reaches the index"):
    val (_, orgs) = DepResolver.completeDep("org.typele", "3.8.4")
    assert(orgs.exists(_.contains("typelevel")), orgs)
    val (_, artifacts) = DepResolver.completeDep("org.typelevel::cats-cor", "3.8.4")
    assert(artifacts.contains("cats-core"), artifacts.take(10)) // suffix elided for `::`
    val (_, versions) = DepResolver.completeDep("org.typelevel::cats-core:2.1", "3.8.4")
    assert(versions.exists(_.startsWith("2.13")), versions.take(10))
    // newest first, semver-ordered
    assertEquals(versions, versions.sorted(using VersionOrder.ordering.reverse))
    assert(VersionOrder.compare(versions.head, versions.last) > 0)
