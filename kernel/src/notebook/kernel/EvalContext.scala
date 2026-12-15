package notebook.kernel

/** Cascade provenance: what initiated the evaluation currently running —
  * set by the kernel loop from the Eval request. For the transaction of a
  * write to a reactive var it is that var ([[Vars.triggerOf]]), which is
  * what `Var.updated` consults.
  */
object EvalContext:
  @volatile private var current: Option[String] = None
  def trigger: Option[String] = current
  private[kernel] def setTrigger(t: Option[String]): Unit = current = t
