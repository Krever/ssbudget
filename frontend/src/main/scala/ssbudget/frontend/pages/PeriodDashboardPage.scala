package ssbudget.frontend.pages

import com.raquo.laminar.api.L.*
import ssbudget.frontend.services.{ApiClient, ArchivedDataService}
import ssbudget.frontend.{Page, Router}
import ssbudget.shared.model.PeriodId

import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}

/** The Dashboard of a closed period: the server rebuilds it as of the end of the period's last day, and the page shows it in the live Dashboard's own
  * code, read-only.
  */
object PeriodDashboardPage {

  def apply(apiClient: ApiClient, id: PeriodId): HtmlElement = {
    val state = Var[Option[Either[String, HtmlElement]]](None)
    div(
      onMountCallback { _ =>
        apiClient.periods.dashboard(id).onComplete {
          case Success(d)  => state.set(Some(Right(new DashboardView(new ArchivedDataService(d), Some(d)).render())))
          case Failure(ex) => state.set(Some(Left(ex.getMessage)))
        }
      },
      child <-- state.signal.map {
        case None              => div(cls := "container-fluid mt-3 text-muted", "Loading…")
        case Some(Right(page)) => page
        case Some(Left(error)) =>
          div(
            cls := "container-fluid mt-3",
            h4("Dashboard of a closed period"),
            div(cls := "alert alert-warning", dataAttr("archive-error") := "", error),
            a(Router.linkTo(Page.Periods), "← periods"),
          )
      },
    )
  }
}
