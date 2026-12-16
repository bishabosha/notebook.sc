package notebook.server

/** The entry point of the distributed application. It exists to say which
  * Java is needed: the server and its HTTP stack are built for Java 21
  * (virtual threads), and on an older one loading [[ServerMain]] fails with a
  * bare `UnsupportedClassVersionError` naming a library class. This object
  * therefore touches nothing but `java.*` before the check — keep it that
  * way.
  */
object Launcher:
  def main(args: Array[String]): Unit =
    val java = Runtime.version().feature()
    if java < 21 then
      System.err.println(
        s"notebook.sc needs Java 21 or later; this is Java $java (${System.getProperty("java.home")})"
      )
      System.exit(1)
    else ServerMain.main(args)
