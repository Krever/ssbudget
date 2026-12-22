package ssbudget.frontend.components

import com.raquo.laminar.api.L.*
import ssbudget.frontend.{Page, Router}
import ssbudget.frontend.auth.AuthState
import ssbudget.frontend.services.{AnalyticsState, ApiClient}

import scala.concurrent.ExecutionContext.Implicits.global

object NavBar {

  def apply(apiClient: ApiClient): HtmlElement = {
    val isOpen = Var(false)

    navTag(
      cls := "navbar navbar-expand-lg navbar-dark bg-dark",
      div(
        cls := "container-fluid",
        a(
          cls    := "navbar-brand",
          href   := "/",
          Router.linkTo(Page.Dashboard),
          "SSBudget",
        ),
        button(
          cls    := "navbar-toggler",
          tpe    := "button",
          onClick --> { _ => isOpen.update(!_) },
          span(cls := "navbar-toggler-icon"),
        ),
        div(
          cls <-- isOpen.signal.map { open =>
            if open then "collapse navbar-collapse show"
            else "collapse navbar-collapse"
          },
          idAttr := "navbarNav",
          ul(
            cls := "navbar-nav me-auto",
            navItem(Page.Dashboard, "Dashboard", isOpen),
            navItem(Page.Accounts, "Accounts", isOpen),
            navItem(Page.Periods, "Periods", isOpen),
            navItem(Page.Banking, "Banking", isOpen),
            navItem(Page.Transactions(), "Transactions", isOpen),
            navItem(Page.Subscriptions(), "Subscriptions", isOpen),
            child <-- AnalyticsState.enabled.map(if _ then navItem(Page.Analytics, "Analytics", isOpen) else emptyNode),
          ),
          ul(
            cls := "navbar-nav",
            navItem(Page.Settings, "Settings", isOpen),
            li(
              cls := "nav-item",
              button(
                cls := "btn btn-outline-light btn-sm ms-2",
                "Logout",
                onClick --> { _ =>
                  val _ = AuthState.logout(apiClient)
                },
              ),
            ),
          ),
        ),
      ),
    )
  }

  private def navItem(page: Page, label: String, isOpen: Var[Boolean]): HtmlElement = {
    li(
      cls := "nav-item",
      a(
        cls <-- Router.currentPageSignal.map { currentPage =>
          // Compare kinds, not pages: a filtered Transactions view still highlights the Transactions tab.
          if Page.kindOf(currentPage) == Page.kindOf(page) then "nav-link active"
          else "nav-link"
        },
        href := Router.absoluteUrlForPage(page),
        Router.linkTo(page),
        onClick --> { _ => isOpen.set(false) },
        label,
      ),
    )
  }
}
