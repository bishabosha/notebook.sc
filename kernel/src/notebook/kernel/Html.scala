package notebook.kernel

import notebook.core.DisplayValue

/** Marks a string as a self-contained HTML page so the frontend renders it in
  * a sandboxed iframe instead of as text. The escape hatch for libraries that
  * emit finished pages (chart reports, styled tables): make it the cell's last
  * expression — `Html(myPage)` — and it displays inline. The page must be
  * self-contained (external scripts load only if the sandbox permits network);
  * it gets no access to the notebook UI's origin.
  */
final case class Html(page: String)

object Html:
  given ValueDisplay[Html] with
    def display(value: Html): DisplayValue = DisplayValue.Html(value.page)
