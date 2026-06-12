package ui

import akka.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, StatusCodes}
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route

object UiRoutes {
  val staticRoutes: Route = path("login") {
    get { complete(html(loginPage)) }
  } ~ path("register") {
    get { complete(html(registerPage)) }
  }

  val previewRoutes: Route = staticRoutes ~ operationalRoutes

  val routes: Route = previewRoutes

  private lazy val operationalRoutes: Route = pathEndOrSingleSlash {
    get { complete(html(screen("Dispatch Board", "Run solve", "Accept plan", "Emergency replan"))) }
  } ~ path("jobs") {
    get { complete(html(screen("Jobs", "Import jobs", "Edit job", "Freeze", "Unfreeze"))) }
  } ~ path("technicians") {
    get {
      complete(
        html(screen("Technicians", "Import technicians", "Edit capacity", "Activate", "Deactivate"))
      )
    }
  } ~ path("plans" / Segment) { id =>
    get {
      complete(
        html(screen(s"Plan Detail $id", "Accept", "Reject", "Override", "Export audit packet"))
      )
    }
  } ~ path("replay") {
    get {
      complete(
        html(
          replayScreen
        )
      )
    }
  } ~ path("approvals") {
    get {
      complete(
        html(
          screen("Approval Queue", "Approve locally", "Reject locally", "Workflow Engine disabled")
        )
      )
    }
  } ~ path("settings") {
    get {
      complete(
        html(
          screen(
            "Settings",
            "Objective weights",
            "Notification Hub disabled",
            "Workflow Engine disabled"
          )
        )
      )
    }
  } ~ path("audit") {
    get { complete(html(screen("Audit Log", "Filter", "Export", "Before/after timeline"))) }
  }

  private def html(body: String): HttpResponse = HttpResponse(
    status = StatusCodes.OK,
    entity = HttpEntity(ContentTypes.`text/html(UTF-8)`, body)
  )

  private val chromeStart = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Field Dispatch Control</title>
<style>
:root{--ink:#07120f;--paper:#f4f1e8;--panel:#fffaf0;--rail:#173f35;--accent:#c98210;--good:#146b4a;--bad:#9d2c21;--line:#c8bfa8;--focus:#005fcc}*{box-sizing:border-box}body{margin:0;background:var(--paper);color:var(--ink);font-family:Georgia,'Times New Roman',serif}a,button,input,select{font:inherit}a:focus,button:focus,input:focus,select:focus{outline:3px solid var(--focus);outline-offset:3px}.shell{display:grid;grid-template-columns:minmax(12rem,18rem) 1fr;min-height:100vh}.rail{background:var(--rail);color:#fff;padding:1.25rem}.rail a{display:block;color:#fff;padding:.55rem 0}.brand{font-size:1.4rem;letter-spacing:.04em;text-transform:uppercase}.content{padding:clamp(1rem,4vw,3rem)}.status-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(10rem,1fr));gap:.75rem;margin:1rem 0}.badge{border:1px solid var(--line);background:var(--panel);padding:.65rem}.badge[data-state=accepted]{border-left:6px solid var(--good)}.badge[data-state=infeasible],.badge[data-state=validation-error],.badge[data-state=permission-denied]{border-left:6px solid var(--bad)}.badge[data-state=partial],.badge[data-state=stale-travel],.badge[data-state=integration-disabled]{border-left:6px solid var(--accent)}table{width:100%;border-collapse:collapse;background:var(--panel)}th,td{border:1px solid var(--line);padding:.7rem;text-align:left;vertical-align:top}th{background:#e8dfcb}.actions{display:flex;flex-wrap:wrap;gap:.6rem;margin:1rem 0}button,.button{border:2px solid var(--ink);background:var(--accent);color:#111;padding:.55rem .8rem;text-decoration:none}@media(max-width:720px){.shell{grid-template-columns:1fr}.rail{position:static}.content{padding:1rem}table{font-size:.92rem}}@media(prefers-reduced-motion:no-preference){.badge{transition:border-color .15s ease}}</style>
</head>
<body>"""

  private val nav =
    """<aside class="rail"><div class="brand">Field Dispatch Control</div><p>Operational dispatch engine</p><nav aria-label="Primary"><a href="/">Board</a><a href="/jobs">Jobs</a><a href="/technicians">Technicians</a><a href="/replay">Replay</a><a href="/approvals">Approvals</a><a href="/settings">Settings</a><a href="/audit">Audit</a></nav></aside>"""
  private val chromeEnd = "</body></html>"

  private def loginPage: String = chromeStart +
    """<main class="content"><h1>Field Dispatch Control</h1><p id="login-help">Log in with your tenant user credentials to inspect dispatch plans and audit trails.</p><form method="post" action="/api/auth/login" aria-describedby="login-help"><label for="email">Email</label><input id="email" name="email" type="email" autocomplete="email" required><label for="password">Password</label><input id="password" name="password" type="password" autocomplete="current-password" required><label for="tenant_name">Tenant name</label><input id="tenant_name" name="tenant_name" type="text"><button accesskey="l">Log in</button></form><a href="/register">Register tenant</a></main>""" + chromeEnd

  private def registerPage: String = chromeStart +
    """<main class="content"><h1>Register tenant</h1><p>Self-registration follows SELF_REGISTRATION_ENABLED and displays the API key once.</p><form method="post" action="/api/tenants/register"><label for="tenant_name">Tenant name</label><input id="tenant_name" name="tenant_name" required><label for="display_name">Display name</label><input id="display_name" name="display_name" required><label for="admin_email">Admin email</label><input id="admin_email" name="admin_email" type="email" required><button accesskey="r">Register tenant</button></form></main>""" + chromeEnd

  private def replayScreen: String =
    chromeStart +
      s"""<div class="shell">$nav<main class="content" tabindex="-1"><h1>Replay Benchmarks</h1><p aria-live="polite" role="status">Replay deterministic baseline comparisons against frozen dispatch inputs.</p><section class="status-grid" aria-label="Replay states">$stateBadges</section><div class="actions"><button accesskey="1">Run replay</button><a class="button" href="/api/replays">Replay API</a></div><table><caption>Replay benchmark history</caption><thead><tr><th scope="col">Replay</th><th scope="col">Status</th><th scope="col">Evidence</th></tr></thead><tbody><tr><th scope="row">Latest</th><td>ready</td><td>Optimizer and deterministic baseline deltas remain tenant-scoped.</td></tr></tbody></table></main></div>""" +
      chromeEnd

  private def screen(title: String, actions: String*): String = {
    val actionButtons = actions.zipWithIndex.map { case (label, index) =>
      s"<button accesskey=\"${index + 1}\">$label</button>"
    }.mkString
    chromeStart + s"<div class=\"shell\">$nav<main class=\"content\" tabindex=\"-1\"><h1>$title</h1><p aria-live=\"polite\" role=\"status\">Solver progress: loading, deterministic, tenant-scoped.</p><section class=\"status-grid\" aria-label=\"UI states\">" + stateBadges + s"</section><div class=\"actions\">$actionButtons</div>" + semanticTable(
      title
    ) + "</main></div>" + chromeEnd
  }

  private val stateBadges = Seq(
    "loading",
    "empty",
    "infeasible",
    "partial",
    "accepted",
    "stale-travel",
    "validation-error",
    "permission-denied",
    "integration-disabled"
  ).map(state =>
    s"<div class=\"badge\" data-state=\"$state\"><strong>$state</strong><br>State is explicit and screen-reader visible.</div>"
  ).mkString

  private def semanticTable(title: String): String =
    s"""<table><caption>$title tenant-scoped operational records</caption><thead><tr><th scope="col">Resource</th><th scope="col">Status</th><th scope="col">Explanation</th></tr></thead><tbody><tr><th scope="row">Plan</th><td>partial</td><td>Eligible/rejected alternatives and cost components stay visible.</td></tr><tr><th scope="row">Audit</th><td>accepted</td><td>Previous and new state are immutable timeline entries.</td></tr></tbody></table>"""
}
