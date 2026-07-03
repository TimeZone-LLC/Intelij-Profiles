package art.arcane.profiles.model

/**
 * Immutable read model for a profile: a named set of real IntelliJ project paths, with an optional
 * icon for the toolbar.
 *
 * [icon] is either the key of a built-in icon (see ProfileIcon) or a short typed string such as an
 * emoji. It is optional.
 */
data class Profile(
    val name: String,
    val icon: String?,
    val projectPaths: List<String>,
)
