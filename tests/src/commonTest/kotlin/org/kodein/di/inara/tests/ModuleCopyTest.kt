package org.kodein.di.inara.tests

import kotlinx.coroutines.test.runTest
import org.kodein.di.inara.Binding
import org.kodein.di.inara.SuspendBinding
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

private object ManualCounterModule : CounterModule {
    override fun next(): Int = 0
    override val instance: Service = Service(0)
    override fun keyed(key: String): Service = instance
}

private object ManualGreeterModule : GreeterModule {
    override val greeting: Greeting = Greeting("Hello")
}

class ModuleCopyTest {
    @Test
    fun copyOfAShadow_copiesItsOverridesAndKeepsReadingTheShadowedModule() {
        var builds = 0
        val module = CounterModule(
            next = Binding.provider { 0 },
            instance = Binding.single { Service(id = builds++) },
            keyed = Binding.multiplex { key -> Binding.single { Service(key.length) } },
        )
        val shadow = module.shadowCounterModule(keyed = Binding.multiplex { key -> Binding.single { Service(key.length * 10) } })

        val copy = shadow.copyCounterModule()

        // Not overridden by the shadow: still the shadowed module's own instance.
        assertSame(module.instance, copy.instance)
        assertSame(shadow.instance, copy.instance)
        // Overridden by the shadow: the copy has its own state.
        assertEquals(30, copy.keyed("abc").id)
        assertNotSame(shadow.keyed("abc"), copy.keyed("abc"))
        assertEquals(1, builds)
    }

    @Test
    fun composedModuleOnAHandWrittenParent_cannotBeCopied() {
        val module = ComposedModule(
            greeterModule = ManualGreeterModule,
            asyncCounterModule = AsyncCounterModule(nextAsync = SuspendBinding.provider { 1 }),
            label = Binding.value("abc"),
        )

        assertEquals("Hello, Ada!", module.greet("Ada"))
        assertFailsWith<IllegalStateException> { module.copyComposedModule() }
        assertFailsWith<IllegalStateException> { module.copyComposedModule(label = Binding.value("xyz")) }
    }

    @Test
    fun swappingInAParentNotBuiltAsThatModule_isAnError() {
        val module = ComposedModule(
            greeting = Binding.value(Greeting("Hi")),
            nextAsync = SuspendBinding.provider { 1 },
            label = Binding.value("abc"),
        )
        val inherited = InheritedModule(greeting = Binding.value(Greeting("Yo")), suffix = Binding.value("!"))

        assertFailsWith<IllegalStateException> { module.copyComposedModule(greeterModule = ManualGreeterModule) }
        // A generated module extending the parent holds bindings typed on its own module, not on the parent.
        assertFailsWith<IllegalStateException> { module.copyComposedModule(greeterModule = inherited) }
    }

    @Test
    fun handWrittenModule_cannotBeCopied() {
        assertFailsWith<IllegalStateException> { ManualCounterModule.copyCounterModule() }
        assertFailsWith<IllegalStateException> { ManualCounterModule.copyCounterModule(next = Binding.provider { 1 }) }
        assertEquals(1, ManualCounterModule.shadowCounterModule(next = Binding.provider { 1 }).next())
    }

    @Test
    fun noArgCopy_returnsADifferentInstance() {
        val module = ComposedModule(
            greeting = Binding.value(Greeting("Hi")),
            nextAsync = SuspendBinding.provider { 1 },
            label = Binding.value("abc"),
        )

        assertNotSame(module, module.copyComposedModule())
    }

    @Test
    fun copy_hasItsOwnSingleton() {
        var builds = 0
        val module = CounterModule(
            next = Binding.provider { 0 },
            instance = Binding.single { Service(id = builds++) },
            keyed = Binding.multiplex { key -> Binding.provider { Service(key.length) } },
        )

        val original = module.instance
        val copy = module.copyCounterModule()

        assertNotSame(original, copy.instance)
        assertSame(copy.instance, copy.instance)
        assertSame(original, module.instance)
        assertEquals(2, builds)
    }

    @Test
    fun copy_hasItsOwnSingleton_whenTheCopyIsAccessedFirst() {
        val module = CounterModule(
            next = Binding.provider { 0 },
            instance = Binding.single { Service(id = 0) },
            keyed = Binding.multiplex { key -> Binding.provider { Service(key.length) } },
        )

        val copy = module.copyCounterModule(next = Binding.provider { 1 })
        val fromCopy = copy.instance
        val fromOriginal = module.instance

        assertNotSame(fromCopy, fromOriginal)
        assertSame(fromCopy, copy.instance)
        assertSame(fromOriginal, module.instance)
    }

    @Test
    fun copy_withAnOverride_readsTheOverrideInItsOwnSingleton() {
        val module = CounterModule(
            next = Binding.provider { 1 },
            instance = Binding.single { Service(id = next()) },
            keyed = Binding.multiplex { key -> Binding.provider { Service(key.length) } },
        )

        val copy = module.copyCounterModule(next = Binding.provider { 2 })

        assertEquals(2, copy.instance.id)
        assertEquals(1, module.instance.id)
    }

    @Test
    fun copy_hasItsOwnMultiplexCache() {
        val module = CounterModule(
            next = Binding.provider { 0 },
            instance = Binding.value(Service(0)),
            keyed = Binding.multiplex { key -> Binding.single { Service(key.length) } },
        )

        val original = module.keyed("abc")
        val copy = module.copyCounterModule()

        assertNotSame(original, copy.keyed("abc"))
        assertSame(copy.keyed("abc"), copy.keyed("abc"))
        assertSame(original, module.keyed("abc"))
    }

    @Test
    fun copy_hasItsOwnSuspendSingleton() = runTest {
        var builds = 0
        val module = ComposedModule(
            greeting = Binding.value(Greeting("Hi")),
            nextAsync = SuspendBinding.single { builds++ },
            label = Binding.value("abc"),
        )

        val original = module.nextAsync()
        val copy = module.copyComposedModule()

        assertEquals(0, original)
        assertEquals(1, copy.nextAsync())
        assertEquals(1, copy.nextAsync())
        assertEquals(0, module.nextAsync())
    }

    @Test
    fun ancestorCopy_ofAGeneratedChild_hasItsOwnSuspendSingleton() = runTest {
        var builds = 0
        val module = ComposedModule(
            greeting = Binding.value(Greeting("Hi")),
            nextAsync = SuspendBinding.single { builds++ },
            label = Binding.value("abc"),
        )

        val original = module.nextAsync()
        // The receiver is an InaraComposedModule, not an InaraAsyncCounterModule: the copy is a whole
        // ComposedModule.
        val copy = module.copyAsyncCounterModule()

        assertTrue(copy is ComposedModule)
        assertEquals(0, original)
        assertEquals(1, copy.nextAsync())
        assertEquals(1, copy.nextAsync())
        assertEquals(0, module.nextAsync())
    }

    @Test
    fun memberOverrideCopy_overridesOnlyTheGivenMember() = runTest {
        val module = ComposedModule(
            greeting = Binding.value(Greeting("Hi")),
            nextAsync = SuspendBinding.provider { 1 },
            label = Binding.value("abc"),
        )

        val copy = module.copyComposedModule(label = Binding.value("xyz"))

        assertEquals("xyz", copy.label)
        assertEquals("Hi, Ada!", copy.greet("Ada"))
        assertEquals(1, copy.nextAsync())
    }

    @Test
    fun memberOverrideCopy_overridesAnInheritedMember() = runTest {
        val module = ComposedModule(
            greeting = Binding.value(Greeting("Hi")),
            nextAsync = SuspendBinding.provider { 1 },
            label = Binding.value("abc"),
        )

        // `greeting` is inherited from GreeterModule: `copyComposedModule` is never ambiguous with
        // `copyGreeterModule`, so `Binding.value` infers its module type without any help.
        val copy = module.copyComposedModule(greeting = Binding.value(Greeting("Hello")))

        assertEquals("Hello, Ada!", copy.greet("Ada"))
        assertEquals("abc", copy.label)
        assertEquals(1, copy.nextAsync())
    }

    @Test
    fun moduleOverrideCopy_swapsOutAWholeParent() = runTest {
        val module = ComposedModule(
            greeting = Binding.value(Greeting("Hi")),
            nextAsync = SuspendBinding.provider { 1 },
            label = Binding.value("abc"),
        )

        val otherGreeter = GreeterModule(greeting = Binding.value(Greeting("Yo")))
        val copy = module.copyComposedModule(greeterModule = otherGreeter)

        assertEquals("Yo, Ada!", copy.greet("Ada"))
        assertEquals("abc", copy.label)
        assertEquals(1, copy.nextAsync())
    }

    @Test
    fun copyOfDefaultBodyMember_stillUsesTheInterfaceDefault() {
        val module = DefaultsModule(name = Binding.value("World"))

        val copy = module.copyDefaultsModule(name = Binding.value("Kotlin"))

        assertEquals("Hello, Kotlin", copy.greeting)
        assertEquals("Hello, Kotlin!!!", copy.shout())
    }

    @Test
    fun chainedCopies_compose() {
        val module = DefaultsModule(name = Binding.value("World"))

        val copy = module
            .copyDefaultsModule(name = Binding.value("A"))
            .copyDefaultsModule(greeting = Binding.value("B"))

        assertEquals("B", copy.greeting)
        assertEquals("B!!!", copy.shout())
    }
}
