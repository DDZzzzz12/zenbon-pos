package org.example.project.infrastructure.security

import io.ktor.http.HttpMethod
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * Guard test: every `/api` route Ktor actually serves must have a matching rule in
 * [RoutePermissions].
 *
 * [org.example.project.infrastructure.plugins.RouteAuthorizationPlugin] runs in the
 * `onCall` phase — before routing resolves — and denies any `/api` path with no
 * registry rule with **403 Forbidden**. A route added without a registry entry is
 * therefore completely unreachable in production, and the 403 is indistinguishable
 * from a 404, which makes the failure very hard to attribute. This test converts
 * that class of bug into a build failure.
 *
 * On TestDb (step 5): the app graph is `testDbApp`'s (the production modules on the test engine), and the routing
 * root is captured in `testDbApp`'s `extraRoutes`, which runs in the app's `routing { }` after every route is mounted.
 */
@Tag("testdb")
@DisplayName("RoutePermissions covers every registered Ktor route")
class RoutePermissionsCoverageTest {
    @Test
    fun `every mounted api route has a permission rule`() {
        val missing = mutableListOf<String>()
        val discovered = mutableListOf<String>()

        // The routing root itself: `extraRoutes` runs in `routing { }` once the module has mounted every route.
        var routingRoot: RoutingNode? = null

        testDbApp(extraRoutes = { routingRoot = this as RoutingNode }) { _, _ ->
            val root = checkNotNull(routingRoot) { "extraRoutes did not run" }
            check(root is RoutingRoot) { "extraRoutes ran below the routing root" }
            for ((path, method) in root.collectApiEndpoints()) {
                discovered += "${method.value} $path"
                if (RoutePermissions.findRule(path, method) == null) {
                    missing += "${method.value} $path"
                }
            }
        }

        assertTrue(
            discovered.isNotEmpty(),
            "Route enumeration found no /api endpoints — the walker is broken, not the registry.",
        )
        assertTrue(
            missing.isEmpty(),
            buildString {
                appendLine("${missing.size} mounted /api route(s) have no RoutePermissions rule.")
                appendLine("They are unreachable in production: RouteAuthorizationPlugin denies them with 403.")
                appendLine("Add a rule for each in RoutePermissions.kt:")
                missing.sorted().forEach { appendLine("  $it") }
            },
        )
    }
}

/**
 * Walks the Ktor routing tree and returns every `(pathTemplate, method)` pair under `/api`.
 *
 * The returned path is Ktor's own template (e.g. `/api/employees/{id}`). Feeding a
 * template back into [RoutePermissions.findRule] is sound because a `{param}` segment in a
 * registry pattern matches any single segment, so a template segment matches iff a real
 * request segment would.
 */
private fun RoutingNode.collectApiEndpoints(): List<Pair<String, HttpMethod>> {
    val result = mutableListOf<Pair<String, HttpMethod>>()

    fun walk(node: RoutingNode) {
        val selector = node.selector
        if (selector is HttpMethodRouteSelector) {
            val path = node.parent?.normalizedPath().orEmpty()
            if (path.startsWith("/api")) {
                result += path to selector.method
            }
        }
        node.children.forEach(::walk)
    }

    walk(this)
    return result.distinct()
}

/** Renders a routing node's full path, dropping non-path selectors (auth, method, etc.). */
private fun RoutingNode.normalizedPath(): String {
    val segments =
        generateSequence(this) { it.parent }
            .mapNotNull { node ->
                val text = node.selector.toString()
                when {
                    // Non-path selectors render as "(authenticate ...)", "(method:GET)", "(header ...)".
                    text.isBlank() || text.startsWith("(") -> null
                    // IgnoreTrailingSlash inserts a TrailingSlashRouteSelector that renders as
                    // "<slash>"; it matches the same path, so it contributes no segment.
                    text == "<slash>" -> null
                    else -> text.trim('/')
                }
            }.filter { it.isNotBlank() }
            .toList()
            .asReversed()
    return "/" + segments.joinToString("/")
}
