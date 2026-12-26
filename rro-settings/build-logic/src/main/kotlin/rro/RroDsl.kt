package rro

/**
 * Common sealed subset type shared by [PropertyUnion] and [PropertyGroup], allowing
 * uniform `or` / `-` set algebra without duplicating operator overloads across builders.
 */
sealed interface PropertySubset<T> {
    val members: List<T>
}

class PropertyGroup<T> internal constructor(
    val dirAlias: String,
    override val members: List<T>
) : PropertySubset<T>

class PropertyUnion<T> internal constructor(
    override val members: List<T>
) : PropertySubset<T>

/**
 * Shared generic DSL builder for both enum-backed and inline `requiredSystemProperty` blocks.
 * Enforces compile-time separation between single values (`T`) and 2+ element subsets ([PropertyUnion]),
 * preventing single-value groups and cross-enum mixups at compile time.
 */
abstract class SystemPropertyBuilder<T> internal constructor(
    protected val dirPrefix: String,
    protected val name: String,
    protected val order: Int
) {
    private val groups = linkedMapOf<String, List<T>>()

    protected abstract fun allDeclaredValues(): List<T>
    protected abstract fun toValueSpec(item: T): RroValueSpec
    protected open fun validateOwnership(items: List<T>) {}
    protected open fun formatItem(item: T): String = item.toString()

    infix fun T.or(other: T): PropertyUnion<T> = makeUnion(listOf(this, other))
    infix fun PropertySubset<T>.or(other: T): PropertyUnion<T> = makeUnion(members + other)
    infix fun T.or(other: PropertySubset<T>): PropertyUnion<T> = makeUnion(listOf(this) + other.members)
    infix fun PropertySubset<T>.or(other: PropertySubset<T>): PropertyUnion<T> = makeUnion(members + other.members)

    /** Selects all declared values except [excluded] (e.g. `allExcept(Region.KOR)`). */
    fun allExcept(vararg excluded: T): PropertyUnion<T> {
        require(excluded.isNotEmpty()) {
            "[RRO Schema Error] allExcept(...) in property '$dirPrefix' requires at least 1 excluded value."
        }
        val excludedList = excluded.toList()
        validateOwnership(excludedList)
        val excludedSpecs = excludedList.map { toValueSpec(it) }.toSet()
        require(excludedSpecs.size == excludedList.size) {
            "[RRO Schema Error] Duplicate excluded values in allExcept(...) of property '$dirPrefix': ${excludedList.map(::formatItem)}"
        }
        return PropertyUnion(allDeclaredValues().filter { toValueSpec(it) !in excludedSpecs })
    }

    operator fun PropertySubset<T>.minus(excluded: T): PropertyUnion<T> =
        subtract(this, listOf(excluded))

    operator fun PropertySubset<T>.minus(excluded: PropertySubset<T>): PropertyUnion<T> =
        subtract(this, excluded.members)

    fun group(dirAlias: String, subset: PropertyUnion<T>): PropertyGroup<T> {
        validateOwnership(subset.members)
        val key = dirAlias.lowercase()
        require(key !in groups) {
            "[RRO Schema Error] Duplicate group '$dirAlias' in property '$dirPrefix'."
        }
        groups[key] = subset.members
        return PropertyGroup(key, subset.members)
    }

    private fun makeUnion(items: List<T>): PropertyUnion<T> {
        validateOwnership(items)
        return PropertyUnion(items)
    }

    private fun subtract(base: PropertySubset<T>, toRemove: List<T>): PropertyUnion<T> {
        validateOwnership(toRemove)
        val baseSpecs = base.members.map { toValueSpec(it) }.toSet()
        val missing = toRemove.filter { toValueSpec(it) !in baseSpecs }
        val label = if (base is PropertyGroup<T>) "group '${base.dirAlias}'" else "subset"
        require(missing.isEmpty()) {
            "[RRO Schema Error] Cannot subtract ${missing.map(::formatItem)} from $label in property '$dirPrefix' " +
                "(not present in ${base.members.map(::formatItem)})."
        }
        val removeSpecs = toRemove.map { toValueSpec(it) }.toSet()
        return PropertyUnion(base.members.filter { toValueSpec(it) !in removeSpecs })
    }

    internal fun build(): RequiredSystemProperty {
        val declared = allDeclaredValues()
        return RequiredSystemProperty(
            dirPrefix = dirPrefix.lowercase(),
            name = name,
            values = declared.map { toValueSpec(it) },
            groups = groups.mapValues { (_, members) -> members.map { toValueSpec(it) } },
            order = order
        )
    }
}

class EnumSystemPropertyBuilder<E : Enum<E>> internal constructor(
    dirPrefix: String,
    name: String,
    private val enumEntries: List<E>,
    order: Int
) : SystemPropertyBuilder<E>(dirPrefix, name, order) {
    private val specByEnum = enumEntries.associateWith { entry ->
        val propVal = if (entry is RroPropertyValue) entry.propertyValue else entry.name
        RroValueSpec(dirToken = entry.name.lowercase(), propertyValue = propVal)
    }

    override fun allDeclaredValues(): List<E> = enumEntries
    override fun toValueSpec(item: E): RroValueSpec = specByEnum.getValue(item)
}

class PropertyValue internal constructor(
    internal val ownerDirPrefix: String,
    internal val spec: RroValueSpec
)

class InlineSystemPropertyBuilder internal constructor(
    dirPrefix: String,
    name: String,
    order: Int
) : SystemPropertyBuilder<PropertyValue>(dirPrefix, name, order) {
    private val declaredValues = mutableListOf<PropertyValue>()

    fun values(vararg rawValues: String) {
        rawValues.forEach { value(it) }
    }

    fun value(propertyValue: String, dirToken: String = propertyValue.lowercase()): PropertyValue {
        val handle = PropertyValue(
            ownerDirPrefix = dirPrefix.lowercase(),
            spec = RroValueSpec(dirToken = dirToken.lowercase(), propertyValue = propertyValue)
        )
        declaredValues += handle
        return handle
    }

    override fun allDeclaredValues(): List<PropertyValue> = declaredValues
    override fun toValueSpec(item: PropertyValue): RroValueSpec = item.spec
    override fun formatItem(item: PropertyValue): String = item.spec.propertyValue

    override fun validateOwnership(items: List<PropertyValue>) {
        val owner = dirPrefix.lowercase()
        items.forEach {
            require(it.ownerDirPrefix == owner) {
                "[RRO Schema Error] Value '${it.spec.propertyValue}' belongs to property '${it.ownerDirPrefix}', not '$owner'."
            }
        }
    }
}
