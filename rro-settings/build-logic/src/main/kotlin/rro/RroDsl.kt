package rro

@DslMarker
annotation class RroDsl

/**
 * Sealed subset type shared by [PropertyUnion] and [PropertyGroup], allowing
 * uniform `or` / `-` set algebra with compile-time generic `<E>` type safety.
 */
sealed interface PropertySubset<E : Enum<E>> {
    val members: List<E>
}

class PropertyGroup<E : Enum<E>> internal constructor(
    val dirAlias: String,
    override val members: List<E>
) : PropertySubset<E>

class PropertyUnion<E : Enum<E>> internal constructor(
    override val members: List<E>
) : PropertySubset<E>

/**
 * Type-safe DSL builder for `requiredSystemProperty<E>(name, dirPrefix) { ... }`.
 * Enforces compile-time separation between single enum values (`E`) and 2+ element subsets
 * ([PropertyUnion]), preventing single-value groups and cross-property mixups at compile time.
 */
@RroDsl
class RequiredSystemPropertyBuilder<E : Enum<E>> internal constructor(
    private val dirPrefix: String,
    private val name: String,
    private val enumEntries: List<E>,
    private val order: Int
) {
    private val groups = linkedMapOf<String, List<E>>()
    private val specByEnum = enumEntries.associateWith { entry ->
        val propVal = if (entry is RroPropertyValue) entry.propertyValue else entry.name
        RroValueSpec(dirToken = entry.name.lowercase(), propertyValue = propVal)
    }

    infix fun E.or(other: E): PropertyUnion<E> = PropertyUnion(listOf(this, other))
    infix fun PropertySubset<E>.or(other: E): PropertyUnion<E> = PropertyUnion(members + other)
    infix fun E.or(other: PropertySubset<E>): PropertyUnion<E> = PropertyUnion(listOf(this) + other.members)
    infix fun PropertySubset<E>.or(other: PropertySubset<E>): PropertyUnion<E> = PropertyUnion(members + other.members)

    /** Selects all enum values except [excluded] (e.g. `allExcept(Region.KOR)`). */
    fun allExcept(vararg excluded: E): PropertyUnion<E> {
        require(excluded.isNotEmpty()) {
            "[RRO Schema Error] allExcept(...) in property '$dirPrefix' requires at least 1 excluded value."
        }
        val excludedSet = excluded.toSet()
        require(excludedSet.size == excluded.size) {
            "[RRO Schema Error] Duplicate excluded values in allExcept(...) of property '$dirPrefix': ${excluded.toList()}"
        }
        return PropertyUnion(enumEntries.filter { it !in excludedSet })
    }

    operator fun PropertySubset<E>.minus(excluded: E): PropertyUnion<E> =
        subtract(this, listOf(excluded))

    operator fun PropertySubset<E>.minus(excluded: PropertySubset<E>): PropertyUnion<E> =
        subtract(this, excluded.members)

    fun group(dirAlias: String, subset: PropertyUnion<E>): PropertyGroup<E> {
        val key = dirAlias.lowercase()
        require(key !in groups) {
            "[RRO Schema Error] Duplicate group '$dirAlias' in property '$dirPrefix'."
        }
        groups[key] = subset.members
        return PropertyGroup(key, subset.members)
    }

    private fun subtract(base: PropertySubset<E>, toRemove: List<E>): PropertyUnion<E> {
        val missing = toRemove.filter { it !in base.members }
        val label = if (base is PropertyGroup<E>) "group '${base.dirAlias}'" else "subset"
        require(missing.isEmpty()) {
            "[RRO Schema Error] Cannot subtract $missing from $label in property '$dirPrefix' (not present in ${base.members})."
        }
        val removeSet = toRemove.toSet()
        return PropertyUnion(base.members.filter { it !in removeSet })
    }

    internal fun build(): RequiredSystemProperty =
        RequiredSystemProperty(
            dirPrefix = dirPrefix.lowercase(),
            name = name,
            values = enumEntries.map { specByEnum.getValue(it) },
            groups = groups.mapValues { (_, members) -> members.map { specByEnum.getValue(it) } },
            order = order
        )
}
