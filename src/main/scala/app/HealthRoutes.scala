package app

import akka.http.scaladsl.model.ContentTypes
import akka.http.scaladsl.model.HttpEntity
import akka.http.scaladsl.server.Directives.*
import akka.http.scaladsl.server.Route

object HealthRoutes {
  val routes: Route =
    path("health") {
      get {
        complete(
          HttpEntity(
            ContentTypes.`application/json`,
            "{\"status\":\"ok\",\"service\":\"field-service-dispatch-optimization-engine\"}"
          )
        )
      }
    }
}
