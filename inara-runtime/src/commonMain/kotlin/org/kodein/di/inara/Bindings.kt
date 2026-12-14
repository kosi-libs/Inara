package org.kodein.di.inara

import kotlinx.atomicfu.locks.ReentrantLock
import kotlinx.atomicfu.locks.withLock
import org.kodein.di.inara.BindingImpls.Uninitialized.ifInitialized
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.reflect.KClass
import kotlin.reflect.typeOf

/**
 * A recipe for producing a [T] on demand, given the module [M] it belongs to and an argument [A].
 *
 * A `@DIModule`-annotated interface's generated builder function takes one `Binding` per member -
 * `M` is always that module's own (leaf) type, so [get]'s body can reach any other member of the
 * module through its `module` receiver. `A` is `Unit` for a member with no parameter.
 *
 * [M] is contravariant: it only ever appears as [get]'s `module` parameter, so a `Binding<Parent,
 * A, T>` is usable wherever a `Binding<Child, A, T>` is expected. A `@DIModule(composed = true)`
 * builder relies on this to hand a parent module's own bindings straight to the composed
 * implementation.
 *
 * Prefer building one through the factories on the [Bindings] companion ([value], [provider],
 * [factory], [single], [weakSingle], [multiplex], and the module-independent [detachedSingle],
 * [detachedWeakSingle] and [detachedMultiplex]), which cover every lifecycle Inara supports. A
 * custom implementation must also decide how it is [copied][copyBinding].
 *
 * [A] and [T] are likewise declared `in`/`out` for the same reason - neither ever appears in an
 * invariant position on any implementation this file builds.
 */
public interface Binding<in M, in A, out T> {
    /** Produces the value for [module] and [arg]. What "produces" means - recomputed on every
     * call, memoized, cached per argument - depends entirely on which [Bindings] factory built
     * this instance. */
    public fun get(module: M, arg: A): T

    /**
     * A copy of this binding for a copied module: same recipe, own state. A binding that keeps
     * state - a memoized value, a per-argument cache - returns a fresh twin with nothing built
     * yet, so the copy never shares it with the original. A stateless binding returns `this`.
     *
     * There is deliberately no default implementation: whoever writes a binding has to decide
     * whether it holds state. Called by the generated `copy(...)` functions.
     */
    public fun copyBinding(): Binding<M, A, T>

    /** Every way to build a [Binding]. */
    @Suppress("UNCHECKED_CAST")
    @OptIn(InternalInaraGeneration::class)
    public companion object Bindings {
        @PublishedApi
        internal inline fun <reified T> cls(): KClass<T & Any>? = typeOf<T>().classifier as? KClass<T & Any>

        /** A [Binding] that always returns [value] - nothing is computed, ever. */
        public inline fun <M, reified T> value(value: T) : Binding<M, Unit, T> =
            BindingImpls.Value(cls<T>(), value)

        /** A [Binding] that runs [provider] on every [get] call - a fresh result each time. */
        public inline fun <M, reified T> provider(noinline provider: M.() -> T) : Binding<M, Unit, T> =
            BindingImpls.Provider(cls<T>(), provider)

        /** A [Binding] that runs [factory] on every [get] call, with the caller's argument - the
         * argument-taking equivalent of [provider]. */
        public inline fun <M, reified A, reified T> factory(noinline factory: M.(A) -> T) : Binding<M, A, T> =
            BindingImpls.Factory(cls<A>(), cls<T>(), factory)

        /**
         * A [Binding] that runs [builder] once and memoizes the result forever - every subsequent
         * [get] returns the same instance without re-running [builder].
         *
         * [safety] controls what happens when the first `get` call is itself concurrent - see
         * [SingleThreadSafety].
         */
        public inline fun <M, reified T> single(
            safety: SingleThreadSafety = SingleThreadSafety.Synchronized,
            noinline builder: M.() -> T
        ) : Binding<M, Unit, T> = when (safety) {
            SingleThreadSafety.Synchronized -> BindingImpls.SynchronizedSingle(cls<T>(), builder)
            SingleThreadSafety.Published -> BindingImpls.PublishedSingle(cls<T>(), builder)
        }

        /**
         * Like [single], but the memoized result is held behind a platform weak reference: once
         * nothing else strongly references it, it may be collected, and the next [get] call
         * rebuilds it. Useful for an expensive-but-recreatable value you don't want to keep alive
         * forever just because a module holds a `Binding` to it.
         */
        public inline fun <M, reified T : Any> weakSingle(
            safety: SingleThreadSafety = SingleThreadSafety.Synchronized,
            noinline builder: M.() -> T
        ) : Binding<M, Unit, T> = when (safety) {
            SingleThreadSafety.Synchronized -> BindingImpls.SynchronizedWeakSingle(T::class, builder)
            SingleThreadSafety.Published -> BindingImpls.PublishedWeakSingle(T::class, builder)
        }

        /**
         * A [Binding] that builds and caches one sub-[Binding] per distinct argument value, via
         * [builder] - the way to give an argument-taking member its own lifecycle (typically
         * wrapping [single] or [provider]) instead of the argument-blind [factory].
         *
         * The cache is never evicted: every distinct argument keeps its sub-[Binding], and whatever
         * that holds, alive for as long as the module is. Use it only for a small, bounded key space
         * - hosts, tenants, an enum. Keyed on something unbounded - a user id, a request id, a
         * timestamp - it is a memory leak; use [factory] there instead. An argument that is an array,
         * or a generated arguments class with an array field, never compares equal to a fresh one, so
         * every call misses and the cache grows by one entry per call.
         */
        public inline fun <M, reified A, reified T> multiplex(
            noinline builder: (A) -> Binding<M, Unit, T>
        ) : Binding<M, A, T> = BindingImpls.Multiplex(cls<A>(), cls<T>(), builder)

        /**
         * Like [single], but the binding never sees the module: [builder] takes no receiver, and
         * the result is a `Binding<Any?, Unit, T>`, which fits the slot of any module.
         *
         * Since nothing it builds can depend on the module, a copy of the module keeps this very
         * binding: `copy`, `shadow` and a composed child all share its one instance. Use it for a
         * resource that must exist once in the application, whereas a plain [single] exists once
         * *per module*.
         *
         * [safety] is the same as on [single].
         */
        public inline fun <reified T> detachedSingle(
            safety: SingleThreadSafety = SingleThreadSafety.Synchronized,
            crossinline builder: () -> T
        ) : Binding<Any?, Unit, T> = BindingImpls.Detached(single<Any?, T>(safety) { builder() })

        /** Like [weakSingle], but detached from the module in the same way as [detachedSingle]: the
         * weakly held instance is shared by every copy of the module. */
        public inline fun <reified T : Any> detachedWeakSingle(
            safety: SingleThreadSafety = SingleThreadSafety.Synchronized,
            crossinline builder: () -> T
        ) : Binding<Any?, Unit, T> = BindingImpls.Detached(weakSingle<Any?, T>(safety) { builder() })

        /**
         * Like [multiplex], but detached from the module in the same way as [detachedSingle]: the
         * per-argument cache is shared by every copy of the module. The sub-bindings [builder]
         * returns are given `null` as their module, since the module must not be reached from here.
         */
        public inline fun <reified A, reified T> detachedMultiplex(
            noinline builder: (A) -> Binding<Any?, Unit, T>
        ) : Binding<Any?, A, T> = BindingImpls.Detached(multiplex<Any?, A, T>(builder))
    }
}

/**
 * Implementation classes backing every [Binding] the [Binding.Bindings] factories produce.
 *
 * Not for direct use - [ShadowDelegate], [ParentDelegate], [Copy] and the functions of the companion are public only because
 * generated `copy(...)`, `shadow(...)` and builder functions need them; the rest is `internal`. Gated
 * behind [InternalInaraGeneration] as a signal, not an enforcement mechanism.
 */
@InternalInaraGeneration
public class BindingImpls {
    public companion object {
        /**
         * [binding]'s [copyBinding], or `null` for `null` - so a default-body member's absent binding
         * stays absent. A `single` builds its own instance in the copy, a `multiplex` starts with an
         * empty cache, a stateless binding is returned as it is.
         */
        @Suppress("UNCHECKED_CAST")
        public fun <B : Binding<*, *, *>?> copyOf(binding: B): B =
            binding?.copyBinding() as B

        /** [override], or a copy (see [copyOf]) of [current] when [override] is [Copy] - what a
         * generated copy does with each member's parameter. An explicit `null` stays `null`. */
        public fun <B : Binding<*, *, *>?> copyOr(override: B, current: B): B =
            if (override === Copy) copyOf(current) else override

        /**
         * Throws unless [binding] is [Copy] or [SuspendBindingImpls.Copy]. Called by [copyFunction],
         * named after an ancestor of [moduleName], for a [member] that [moduleName] redeclares in a way
         * [copyFunction]'s parameter does not fit (a narrower type, its own arguments class, no default
         * body): on a [moduleName], that member can only be copied there, and is overridden through
         * [moduleCopyFunction].
         */
        public fun requireCopy(binding: Any?, member: String, copyFunction: String, moduleName: String, moduleCopyFunction: String) {
            if (binding === Copy || binding === SuspendBindingImpls.Copy) return
            throw IllegalArgumentException(
                "$copyFunction cannot override '$member' on a $moduleName, which redeclares it: use $moduleCopyFunction instead."
            )
        }

        /** Throws for the copy of a [ParentDelegate] over [parent], which is not a [parentName] built by
         * Inara: the module composed from it does not hold the bindings of its members, so it cannot
         * give them their own state. */
        public fun parentNotCopyable(parent: KClass<*>, parentName: String): Nothing = throw IllegalStateException(
            "This module reads the members of its $parentName parent from a ${parent.simpleName ?: "module"}, " +
                "which is not a $parentName built by Inara: it cannot be copied. " +
                "Compose it from a $parentName built with its own builder to copy it."
        )

        /** Throws for a generated copy function called on [module], which was not generated by Inara:
         * it has no bindings, so it cannot be copied - only shadowed. */
        public fun notCopyable(module: Any, moduleName: String): Nothing = throw IllegalStateException(
            "${module::class.simpleName ?: "This module"} was not generated by Inara: it cannot be copied as a $moduleName. " +
                "Use shadow$moduleName instead, which reads its members without copying them."
        )
    }

    /**
     * The default value of every parameter of a generated `copy<Module>(...)` function: "a copy of the
     * binding the module holds for this member" (see [copyOr]). A `Binding<Any?, Any?, Nothing>` fits
     * the slot of any member, but is never itself held by a module, nor read.
     */
    public object Copy : Binding<Any?, Any?, Nothing> {
        override fun get(module: Any?, arg: Any?): Nothing =
            throw IllegalStateException("BindingImpls.Copy is a marker for a generated copy function, not a binding.")
        override fun copyBinding(): Binding<Any?, Any?, Nothing> = this
        override fun toString(): String = "[copy]"
    }

    @PublishedApi
    internal class Value<in M, out T>(private val cls: KClass<T & Any>?, private val value: T) : Binding<M, Unit, T> {
        override fun get(module: M, arg: Unit): T = value
        override fun copyBinding() = this
        override fun toString(): String = "value ( ${cls?.simpleName ?: "?"} )"
    }

    @PublishedApi
    internal class Provider<in M, out T>(private val cls: KClass<T & Any>?, private val provider: M.() -> T) : Binding<M, Unit, T> {
        override fun get(module: M, arg: Unit): T = provider(module)
        override fun copyBinding() = this
        override fun toString(): String = "provider { ${cls?.simpleName ?: "?"} }"
    }

    @PublishedApi
    internal class Factory<in M, in A, out T>(private val aCls: KClass<A & Any>?, private val tCls: KClass<T & Any>?, private val factory: M.(A) -> T) : Binding<M, A, T> {
        override fun get(module: M, arg: A): T = factory(module, arg)
        override fun copyBinding() = this
        override fun toString(): String = "factory { ${aCls?.simpleName ?: "?"} -> ${tCls?.simpleName ?: "?"} }"
    }

    /**
     * A member a generated `shadow(...)` does not override: [delegate] reads it off the shadowed module,
     * whose runtime class is [cls] (named by [toString]), on every [get]
     * (`= BindingImpls.ShadowDelegate(this@shadow::class) { this@shadow.member }`).
     *
     * The member belongs to the shadowed module, which evaluates it against itself and keeps its state:
     * a copy of the shadow keeps reading it there, so this is its own [copyBinding]. Only the members
     * the shadow overrides are its own, and get their own state in a copy.
     */
    public class ShadowDelegate<in M : Any, in A, out T>(private val cls: KClass<out M>, private val delegate: M.(A) -> T) : Binding<M, A, T> {
        override fun get(module: M, arg: A): T = delegate(module, arg)
        override fun copyBinding(): Binding<M, A, T> = this
        override fun toString(): String = "[delegated to ${cls.simpleName ?: "?"}]"
    }

    /**
     * A member a `@DIModule(composed = true)` module takes from a parent that is not the module Inara
     * generated for [parentName] - a hand-written implementation, or a module extending it - so whose
     * binding cannot be shared: [delegate] reads it off that parent, whose runtime class is [cls], on
     * every [get] (see `ModuleFileGenerator.parentBindingCode`).
     *
     * The composed module does not hold the binding of the member, so it cannot give it its own state:
     * its [copyBinding] throws (see [parentNotCopyable]) rather than let a copy share the parent's.
     */
    public class ParentDelegate<in M : Any, in A, out T>(
        private val cls: KClass<*>,
        private val parentName: String,
        private val delegate: M.(A) -> T,
    ) : Binding<M, A, T> {
        override fun get(module: M, arg: A): T = delegate(module, arg)
        override fun copyBinding(): Binding<M, A, T> = parentNotCopyable(cls, parentName)
        override fun toString(): String = "[delegated to ${cls.simpleName ?: "?"}]"
    }

    /** Backs the `detached*` factories: calls [binding] with a `null` module, whatever module it is
     * read through, so nothing it builds can reach (or depend on) the module. Having no
     * module-dependent state to rebuild, it is its own [copyBinding]. */
    @PublishedApi
    internal class Detached<in A, out T>(private val binding: Binding<Any?, A, T>) : Binding<Any?, A, T> {
        override fun get(module: Any?, arg: A): T = binding.get(null, arg)
        override fun copyBinding(): Binding<Any?, A, T> = this
        override fun toString(): String = "detached $binding"
    }

    internal object Uninitialized {
        inline fun <T> Any?.ifInitialized(then: (T) -> Unit) {
            @Suppress("UNCHECKED_CAST")
            if (this !== Uninitialized) then(this as T)
        }
    }

    @PublishedApi
    internal class SynchronizedSingle<in M, out T>(private val cls: KClass<T & Any>?, private val builder: M.() -> T) : Binding<M, Unit, T> {
        @Volatile private var value: Any? = Uninitialized
        private val lock = ReentrantLock()
        override fun get(module: M, arg: Unit): T {
            value.ifInitialized<T> { return it }
            return lock.withLock {
                value.ifInitialized<T> { return it }
                builder(module).also { value = it }
            }
        }
        override fun copyBinding() = SynchronizedSingle(cls, builder)
        override fun toString(): String = "single(Synchronized) { ${cls?.simpleName ?: "?"} }"
    }

    @OptIn(ExperimentalAtomicApi::class)
    @PublishedApi
    internal class PublishedSingle<in M, out T>(private val cls: KClass<T & Any>?, private val builder: M.() -> T) : Binding<M, Unit, T> {
        private val ref: AtomicReference<Any?> = AtomicReference(Uninitialized)
        override fun get(module: M, arg: Unit): T {
            ref.load().ifInitialized<T> { return it }
            builder(module).also {
                if (ref.compareAndSet(Uninitialized, it)) return it
            }
            @Suppress("UNCHECKED_CAST") return ref.load() as T
        }
        override fun copyBinding() = PublishedSingle(cls, builder)
        override fun toString(): String = "single(Published) { ${cls?.simpleName ?: "?"} }"
    }

    @PublishedApi
    internal class SynchronizedWeakSingle<in M, out T : Any>(private val cls: KClass<T>, private val builder: M.() -> T) : Binding<M, Unit, T> {
        @Volatile private var ref: Any? = Uninitialized
        private val lock = ReentrantLock()
        override fun get(module: M, arg: Unit): T {
            ref.ifInitialized<WeakRef<T>> { r -> r.value?.let { return it } }
            return lock.withLock {
                ref.ifInitialized<WeakRef<T>> { r -> r.value?.let { return it } }
                builder(module).also {
                    ref = WeakRef(it)
                }
            }
        }
        override fun copyBinding() = SynchronizedWeakSingle(cls, builder)
        override fun toString(): String = "weakSingle(Synchronized) { ${cls.simpleName ?: "?"} }"
    }

    @OptIn(ExperimentalAtomicApi::class)
    @PublishedApi
    internal class PublishedWeakSingle<in M, out T : Any>(private val cls: KClass<T>, private val builder: M.() -> T) : Binding<M, Unit, T> {
        private val refRef: AtomicReference<Any?> = AtomicReference(Uninitialized)
        override fun get(module: M, arg: Unit): T {
            // Built at most once and reused across CAS retries: a lost race must not re-run the
            // caller's builder.
            var newValue: T? = null
            while (true) {
                val ref = refRef.load()
                ref.ifInitialized<WeakRef<T>> { r -> r.value?.let { return it } }
                if (newValue == null) newValue = builder(module)
                if (refRef.compareAndSet(ref, WeakRef(newValue))) {
                    return newValue
                }
            }
        }
        override fun copyBinding() = PublishedWeakSingle(cls, builder)
        override fun toString(): String = "weakSingle(Published) { ${cls.simpleName ?: "?"} }"
    }

    @OptIn(ExperimentalAtomicApi::class)
    @PublishedApi
    internal class Multiplex<in M, in A, out T>(private val aCls: KClass<A & Any>?, private val tCls: KClass<T & Any>?, private val delegate: (A) -> Binding<M, Unit, T>) : Binding<M, A, T> {
        private val bindingsRef: AtomicReference<Map<A, Binding<M, Unit, T>>> = AtomicReference(HashMap())

        /**
         * The cache is an immutable [Map] swapped in by CAS. Adding the k-th distinct argument does
         * `map + (arg to …)`, which copies the whole map, so filling n arguments is O(n²) overall.
         * This is deliberate, not an oversight: an argument that is already cached - the
         * overwhelmingly common case once warm - is then a single lock-free read with no allocation
         * and no contention, and `multiplex` is only supported for a small, bounded key space (see
         * [Binding.Bindings.multiplex]). Taking a lock on every `get` would tax that common path to
         * speed up a one-time cost on a map that is not meant to grow large.
         */
        override fun get(module: M, arg: A): T {
            // Built at most once and reused across CAS retries: a lost race must not re-run the
            // caller's delegate.
            var newBinding: Binding<M, Unit, T>? = null
            while (true) {
                val map = bindingsRef.load()
                val binding = map[arg]
                if (binding != null) {
                    return binding.get(module, Unit)
                }
                if (newBinding == null) newBinding = delegate(arg)
                val newMap = map + (arg to newBinding)
                if (bindingsRef.compareAndSet(map, newMap)) {
                    return newBinding.get(module, Unit)
                }
            }
        }
        override fun copyBinding(): Binding<M, A, T> = Multiplex(aCls, tCls, delegate)
        override fun toString(): String = "multiplex { ${aCls?.simpleName ?: "?"} -> ${tCls?.simpleName ?: "?"} }"
    }
}
