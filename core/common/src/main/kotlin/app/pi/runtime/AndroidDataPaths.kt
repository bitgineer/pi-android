package app.pi.runtime

/**
 * Pure Android data-path normalization shared across `:core:common`, `:core:designsystem`,
 * and `:app` runtime path resolvers.
 *
 * Maps `/data/user/0/<pkg>/...` onto the canonical `/data/data/<pkg>/...` spelling used by
 * Termux and guest tools so path-prefix matching stays consistent across Android versions.
 */
object AndroidDataPaths {
    fun normalize(path: String): String =
        if (path.startsWith("/data/user/0/")) {
            "/data/data/" + path.removePrefix("/data/user/0/")
        } else {
            path
        }
}
