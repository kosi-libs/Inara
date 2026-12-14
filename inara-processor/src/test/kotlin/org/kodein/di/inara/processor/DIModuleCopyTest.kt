@file:OptIn(ExperimentalCompilerApi::class)

package org.kodein.di.inara.processor

import com.tschuchort.compiletesting.KotlinCompilation.ExitCode
import com.tschuchort.compiletesting.SourceFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi

/**
 * Golden test: verifies the exact shape of the `copy<Module>` extension function(s) and of the
 * `Inara<Module>Copy` interface generated alongside the implementation class(es)/builder(s), and how
 * a copy behaves - see [buildCopyFunctions].
 */
class DIModuleCopyTest {

    /** [this] without whitespace, nor trailing commas: KotlinPoet wraps a long parameter list. */
    private fun String.compact(): String = replace(Regex("\\s+"), "").replace(",)", ")")

    private fun assertContainsCode(expected: String, generated: String) =
        assertTrue(expected.compact() in generated.compact(), generated)

    @Test
    fun simpleModule_generatesNoArgAndMemberOverrideCopy() {
        val source = SourceFile.kotlin(
            "GreetingModule.kt",
            """
            package sample.copy

            import org.kodein.di.inara.DIModule

            class HttpClient
            class Context

            @DIModule
            interface NetworkModule {
                val baseUrl: String
                fun httpClient(): HttpClient
                fun context(id: Int): Context
            }
            """
        )

        val compilation = compile(source)
        assertEquals(ExitCode.OK, compilation.exitCode, compilation.messages)

        val generated = compilation.generatedSource("sample/copy", "InaraNetworkModule.kt")

        assertTrue("@file:OptIn(InternalInaraGeneration::class)" in generated, generated)
        assertEquals(2, Regex("""fun NetworkModule\.copyNetworkModule\(""").findAll(generated).count(), generated)

        // Every copy function calls the receiver's copy function, which only a generated module has.
        val receiver = "(this as? InaraNetworkModuleCopy ?: BindingImpls.notCopyable(this, \"NetworkModule\")).inaraCopy_sample_copy_NetworkModule("
        assertTrue("public fun NetworkModule.copyNetworkModule(): NetworkModule = $receiver" in generated, generated)
        assertTrue("baseUrl = BindingImpls.Copy," in generated, generated)

        // Each parameter of the member-override copy defaults to a copy of the receiver's binding.
        assertTrue("baseUrl: Binding<NetworkModule, Unit, String> = BindingImpls.Copy," in generated, generated)
        assertTrue("httpClient: Binding<NetworkModule, Unit, HttpClient> = BindingImpls.Copy," in generated, generated)
        assertTrue("context: Binding<NetworkModule, Int, Context> = BindingImpls.Copy," in generated, generated)
        assertTrue("): NetworkModule = $receiver" in generated, generated)
        assertTrue("baseUrl = baseUrl," in generated, generated)
    }

    @Test
    fun copyInterface_isImplementedByTheGeneratedClass() {
        val source = SourceFile.kotlin(
            "NetworkModule.kt",
            """
            package sample.copy

            import org.kodein.di.inara.DIModule

            @DIModule
            interface NetworkModule {
                val baseUrl: String
                fun httpClient(): Any
            }
            """
        )

        val compilation = compile(source)
        assertEquals(ExitCode.OK, compilation.exitCode, compilation.messages)

        val generated = compilation.generatedSource("sample/copy", "InaraNetworkModule.kt")

        assertTrue("@InternalInaraGeneration\npublic interface InaraNetworkModuleCopy {" in generated, generated)
        // The parameters are sorted by name: a module read from a library lists its members in another order.
        assertContainsCode(
            "public fun inaraCopy_sample_copy_NetworkModule(baseUrl: Binding<NetworkModule, Unit, String>, httpClient: Binding<NetworkModule, Unit, Any>): NetworkModule\n}",
            generated,
        )
        assertTrue(") : NetworkModule,\n    InaraNetworkModuleCopy {" in generated, generated)
        assertContainsCode(
            "): NetworkModule = InaraNetworkModule(" +
                "baseUrlBinding = BindingImpls.copyOr(baseUrl, this.baseUrlBinding)," +
                "httpClientBinding = BindingImpls.copyOr(httpClient, this.httpClientBinding))",
            generated,
        )
    }

    @Test
    fun childModule_implementsTheCopyFunctionOfEveryAncestor() {
        val source = SourceFile.kotlin(
            "Modules.kt",
            """
            package sample.copy

            import org.kodein.di.inara.DIModule

            @DIModule
            interface NetworkModule {
                val baseUrl: String
            }

            @DIModule
            interface WebModule : NetworkModule {
                fun webSocketClient(): Any
            }

            @DIModule
            interface AppModule : WebModule {
                val name: String
            }
            """
        )

        val compilation = compile(source)
        assertEquals(ExitCode.OK, compilation.exitCode, compilation.messages)

        val web = compilation.generatedSource("sample/copy", "InaraWebModule.kt")
        assertTrue("public interface InaraWebModuleCopy : InaraNetworkModuleCopy {" in web, web)
        // A copy as a NetworkModule is a copy of the whole WebModule.
        assertTrue(
            Regex(
                Regex.escape("override fun inaraCopy_sample_copy_NetworkModule(baseUrl: Binding<NetworkModule, Unit, String>): NetworkModule = inaraCopy_sample_copy_WebModule(") + "\\s*" +
                    Regex.escape("baseUrl = baseUrl,") + "\\s*" +
                    Regex.escape("webSocketClient = BindingImpls.Copy,")
            ).containsMatchIn(web),
            web,
        )

        // Only the closest ancestor is extended, but every ancestor's function is implemented.
        val app = compilation.generatedSource("sample/copy", "InaraAppModule.kt")
        assertTrue("public interface InaraAppModuleCopy : InaraWebModuleCopy {" in app, app)
        assertTrue("override fun inaraCopy_sample_copy_NetworkModule(" in app, app)
        assertTrue("override fun inaraCopy_sample_copy_WebModule(" in app, app)
    }

    @Test
    fun memberlessModule_generatesOnlyNoArgCopy() {
        val source = SourceFile.kotlin(
            "EmptyModule.kt",
            """
            package sample.copy

            import org.kodein.di.inara.DIModule

            @DIModule
            interface EmptyModule
            """
        )

        val compilation = compile(source)
        assertEquals(ExitCode.OK, compilation.exitCode, compilation.messages)

        val generated = compilation.generatedSource("sample/copy", "InaraEmptyModule.kt")

        assertEquals(1, Regex("""fun EmptyModule\.copyEmptyModule\(""").findAll(generated).count(), generated)
        assertTrue(
            Regex(
                Regex.escape("public fun EmptyModule.copyEmptyModule(): EmptyModule = (this as? InaraEmptyModuleCopy ?: BindingImpls.notCopyable(this, \"EmptyModule\")).inaraCopy_sample_copy_EmptyModule(") + "\\s*\\)"
            ).containsMatchIn(generated),
            generated,
        )
    }

    @Test
    fun defaultBodyMember_copyParameterStaysNullable() {
        val source = SourceFile.kotlin(
            "DefaultsModule.kt",
            """
            package sample.copy

            import org.kodein.di.inara.DIModule

            @DIModule
            interface DefaultsModule {
                val name: String
                fun greeting(): String = "Hello, ${'$'}name"
            }
            """
        )

        val compilation = compile(source)
        assertEquals(ExitCode.OK, compilation.exitCode, compilation.messages)

        val generated = compilation.generatedSource("sample/copy", "InaraDefaultsModule.kt")

        assertTrue("name: Binding<DefaultsModule, Unit, String> = BindingImpls.Copy," in generated, generated)

        // greeting (default implementation): parameter is still nullable so a caller can pass an
        // explicit `null` to force the interface's own body back. Its default copies the receiver's
        // binding, which is itself `null` when the member was never bound - the body then re-runs
        // against the *new* module, seeing `name` if that's overridden in the same call.
        assertContainsCode("greeting: Binding<DefaultsModule, Unit, String>? = BindingImpls.Copy): DefaultsModule", generated)
        assertContainsCode("fun inaraCopy_sample_copy_DefaultsModule(greeting: Binding<DefaultsModule, Unit, String>?, name: Binding<DefaultsModule, Unit, String>)", generated)

        // The builder function's parameter for a default-body member is unchanged: `? = null`.
        assertTrue("greeting: Binding<DefaultsModule, Unit, String>? = null" in generated, generated)
    }

    @Test
    fun suspendMember_copyUsesSuspendCopy() {
        val source = SourceFile.kotlin(
            "AsyncModule.kt",
            """
            package sample.copy

            import org.kodein.di.inara.DIModule

            @DIModule
            interface AsyncModule {
                suspend fun load(): String
            }
            """
        )

        val compilation = compile(source)
        assertEquals(ExitCode.OK, compilation.exitCode, compilation.messages)

        val generated = compilation.generatedSource("sample/copy", "InaraAsyncModule.kt")

        assertTrue("load: SuspendBinding<AsyncModule, Unit, String> = SuspendBindingImpls.Copy" in generated, generated)
        assertTrue("loadBinding = SuspendBindingImpls.copyOr(load, this.loadBinding)," in generated, generated)
    }

    @Test
    fun internalModule_copyFunctionsAreInternal() {
        val source = SourceFile.kotlin(
            "InternalModule.kt",
            """
            package sample.copy

            import org.kodein.di.inara.DIModule

            @DIModule
            internal interface InternalModule {
                val secret: String
            }
            """
        )

        val compilation = compile(source)
        assertEquals(ExitCode.OK, compilation.exitCode, compilation.messages)

        val generated = compilation.generatedSource("sample/copy", "InaraInternalModule.kt")

        // The implementation class and the copy interface mirror the interface's visibility - internal
        // here, so they can't expose the internal InternalModule supertype.
        assertTrue("@InternalInaraGeneration\n@InaraGenerated(format = 2)\ninternal class InaraInternalModule(" in generated, generated)
        assertTrue("@InternalInaraGeneration\ninternal interface InaraInternalModuleCopy {" in generated, generated)
        assertTrue("internal fun InternalModule.copyInternalModule(): InternalModule = (this as? InaraInternalModuleCopy" in generated, generated)
        assertTrue(
            Regex("""internal fun InternalModule\.copyInternalModule\(\s*secret""").containsMatchIn(generated),
            generated,
        )
    }

    @Test
    fun composedModule_generatesThreeCopyOverloads() {
        val source = SourceFile.kotlin(
            "ComposedModules.kt",
            """
            package sample.copy.inheritance

            import org.kodein.di.inara.DIModule

            class TypeA
            class TypeB
            class TypeC

            @DIModule
            interface Module1 { val a: TypeA }

            @DIModule
            interface Module2 { val b: TypeB }

            @DIModule(composed = true)
            interface Module3 : Module1, Module2 { val c: TypeC }
            """
        )

        val compilation = compile(source)
        assertEquals(ExitCode.OK, compilation.exitCode, compilation.messages)

        val generated = compilation.generatedSource("sample/copy/inheritance", "InaraModule3.kt")

        assertEquals(3, Regex("""fun Module3\.copyModule3\(""").findAll(generated).count(), generated)

        val receiver = "(this as? InaraModule3Copy ?: BindingImpls.notCopyable(this, \"Module3\")).inaraCopy_sample_copy_inheritance_Module3("
        assertTrue("public fun Module3.copyModule3(): Module3 = $receiver" in generated, generated)

        // Member-override overload: one parameter per member, inherited included, all on Module3.
        assertTrue("a: Binding<Module3, Unit, TypeA> = BindingImpls.Copy," in generated, generated)
        assertTrue("c: Binding<Module3, Unit, TypeC> = BindingImpls.Copy," in generated, generated)

        // Module-override overload: one parameter per @DIModule parent, defaulting to the receiver. An
        // inherited member of a swapped parent takes a copy of the new parent's binding, any other
        // member a copy of the receiver's.
        assertTrue("public fun Module3.copyModule3(module1: Module1 = this, module2: Module2 = this): Module3 = $receiver" in generated, generated)
        assertTrue(
            "a = if (module1 !== this@copyModule3) BindingImpls.copyOf(if (module1 is InaraModule1) module1.aBinding else BindingImpls.ParentDelegate(module1::class, \"Module1\") { module1.a }) else BindingImpls.Copy," in generated,
            generated,
        )
        val moduleOverrideCall = generated.substringAfter("copyModule3(module1: Module1 = this").substringBefore("fun Module3.shadowModule3")
        assertTrue("c = BindingImpls.Copy," in moduleOverrideCall, generated)
    }

    @Test
    fun plainModule_generatesOnlyTwoCopyOverloads() {
        val source = SourceFile.kotlin(
            "PlainInheritance.kt",
            """
            package sample.copy.inheritance

            import org.kodein.di.inara.DIModule

            class TypeA
            class TypeB
            class TypeC

            @DIModule
            interface Module1 { val a: TypeA }

            @DIModule
            interface Module2 { val b: TypeB }

            @DIModule
            interface Module3 : Module1, Module2 { val c: TypeC }
            """
        )

        val compilation = compile(source)
        assertEquals(ExitCode.OK, compilation.exitCode, compilation.messages)

        val generated = compilation.generatedSource("sample/copy/inheritance", "InaraModule3.kt")

        assertEquals(2, Regex("""fun Module3\.copyModule3\(""").findAll(generated).count(), generated)
        assertTrue("public interface InaraModule3Copy : InaraModule1Copy, InaraModule2Copy {" in generated, generated)
        assertTrue("a: Binding<Module3, Unit, TypeA> = BindingImpls.Copy," in generated, generated)
        assertTrue("b: Binding<Module3, Unit, TypeB> = BindingImpls.Copy," in generated, generated)
        assertTrue("c: Binding<Module3, Unit, TypeC> = BindingImpls.Copy," in generated, generated)
    }

    private fun runHarness(source: SourceFile, pkg: String): Array<Any?> {
        val compilation = compile(source)
        assertEquals(ExitCode.OK, compilation.exitCode, compilation.messages)
        val harnessClass = compilation.classLoader.loadClass("$pkg.Harness")
        @Suppress("UNCHECKED_CAST")
        return harnessClass.getMethod("run").invoke(null) as Array<Any?>
    }

    @Test
    fun copy_givesTheCopyItsOwnSingles() {
        val results = runHarness(
            SourceFile.kotlin(
                "CopyBehaviour.kt",
                """
                package sample.copybehaviour

                import org.kodein.di.inara.DIModule
                import org.kodein.di.inara.Binding.Bindings.single
                import org.kodein.di.inara.Binding.Bindings.value
                import org.kodein.di.inara.Binding.Bindings.multiplex
                import org.kodein.di.inara.Binding.Bindings.provider

                @DIModule
                interface MyModule {
                    val name: String
                    val hello: String
                    val shared: Any
                    fun tagged(id: Int): Any
                    fun greeting(): String = "Hi, ${'$'}name"
                }

                object Harness {
                    @JvmStatic
                    fun run(): Array<Any?> {
                        val parent = MyModule(
                            name = value("John"),
                            hello = single { "Hello, ${'$'}name" },
                            shared = single { Any() },
                            tagged = multiplex { _: Int -> single { Any() } },
                        )
                        val builtBefore = parent.shared
                        val child = parent.copyMyModule(name = value("Jane"))
                        val again = parent.copyMyModule()
                        return arrayOf(
                            child.hello, parent.hello,
                            builtBefore === child.shared, builtBefore === parent.shared,
                            child.shared === child.shared,
                            parent.tagged(1) === child.tagged(1), child.tagged(1) === child.tagged(1),
                            again.shared === parent.shared, again !== parent, again.name,
                            child.greeting(),
                        )
                    }
                }
                """
            ),
            "sample.copybehaviour",
        )

        assertEquals("Hello, Jane", results[0])
        assertEquals("Hello, John", results[1])
        assertEquals(false, results[2]) // a single built before the copy is rebuilt by the copy
        assertEquals(true, results[3])
        assertEquals(true, results[4])
        assertEquals(false, results[5]) // multiplex caches are separate
        assertEquals(true, results[6])
        assertEquals(false, results[7]) // copy() with no argument is a fresh module too
        assertEquals(true, results[8])
        assertEquals("John", results[9])
        assertEquals("Hi, Jane", results[10]) // a default-body member stays unbound and re-runs
    }

    @Test
    fun parentSwapCopy_copiesTheNewParentsBindingsButTheComposedBuilderSharesThem() {
        val results = runHarness(
            SourceFile.kotlin(
                "CopyComposed.kt",
                """
                package sample.copycomposed

                import org.kodein.di.inara.DIModule
                import org.kodein.di.inara.Binding.Bindings.single

                @DIModule
                interface Greeter { val service: Any }

                @DIModule(composed = true)
                interface App : Greeter { val other: Any }

                object Harness {
                    @JvmStatic
                    fun run(): Array<Any?> {
                        val greeter = Greeter(service = single { Any() })
                        val app = App(greeter, other = single { Any() })
                        val swapped = app.copyApp(greeter = greeter)
                        return arrayOf(app.service === greeter.service, swapped.service === greeter.service, swapped.service === app.service)
                    }
                }
                """
            ),
            "sample.copycomposed",
        )

        assertEquals(true, results[0]) // the composed builder shares the parent's binding
        assertEquals(false, results[1]) // the swapped-in parent keeps its singles to itself
        assertEquals(false, results[2])
    }

    /**
     * An inherited 2+-parameter member shares its arguments class with the parent introducing it, so
     * a composed child holds the parent's own binding for it - not a delegate over the parent, whose
     * `copyBinding()` would return itself. Copying the child must give it its own `multiplex` cache,
     * exactly as for a 1-parameter member, and so must swapping the parent in.
     */
    @Test
    fun copyOfComposedModule_givesInheritedMultiParameterMembersTheirOwnState() {
        val results = runHarness(
            SourceFile.kotlin(
                "CopyComposedMultiParam.kt",
                """
                package sample.copycomposedmulti

                import org.kodein.di.inara.DIModule
                import org.kodein.di.inara.Binding.Bindings.multiplex
                import org.kodein.di.inara.Binding.Bindings.single
                import org.kodein.di.inara.Binding.Bindings.value

                @DIModule
                interface Tagger {
                    fun one(id: Int): Any
                    fun two(id: Int, label: String): Any
                }

                @DIModule(composed = true)
                interface App : Tagger { val other: Any }

                object Harness {
                    @JvmStatic
                    fun run(): Array<Any?> {
                        val tagger = Tagger(
                            one = multiplex { _: Int -> single { Any() } },
                            two = multiplex { _: TaggerBindingArguments.Two -> single { Any() } },
                        )
                        val app = App(tagger, other = value(Any()))
                        val copy = app.copyApp()
                        val swapped = app.copyApp(tagger = tagger)
                        return arrayOf(
                            copy.one(1) === app.one(1),
                            copy.two(1, "a") === app.two(1, "a"),
                            swapped.two(1, "a") === tagger.two(1, "a"),
                        )
                    }
                }
                """
            ),
            "sample.copycomposedmulti",
        )

        // [0] 1-parameter member: the copy has its own multiplex cache
        // [1] 2-parameter member: the copy has its own multiplex cache
        // [2] 2-parameter member: the swapped-in parent keeps its multiplex cache to itself
        assertEquals(listOf<Any?>(false, false, false), results.toList())
    }

    @Test
    fun formerCopy_isNoLongerGenerated() {
        val compilation = compile(
            SourceFile.kotlin(
                "App.kt",
                """
                package sample.copy.former

                import org.kodein.di.inara.DIModule

                @DIModule
                interface Greeter { val greeting: String }

                @DIModule(composed = true)
                interface App : Greeter { val name: String }
                """
            )
        )
        assertEquals(ExitCode.OK, compilation.exitCode, compilation.messages)

        val generated = compilation.generatedSource("sample/copy/former", "InaraApp.kt")
        assertEquals(0, Regex("""fun App\.copy\(""").findAll(generated).count(), generated)
        assertEquals(3, Regex("""fun App\.copyApp\(""").findAll(generated).count(), generated)
        assertTrue("@Deprecated" !in generated, generated)
    }

    @Test
    fun copyOverridingOnlyInheritedMembers_needsNoTypeHint() {
        // With every module's copy named `copy`, this call matched the parent's `copy` as well as the
        // child's, and `Binding.value`'s module type could not be inferred.
        val results = runHarness(
            SourceFile.kotlin(
                "Inherited.kt",
                """
                package sample.copyinherited

                import org.kodein.di.inara.DIModule
                import org.kodein.di.inara.Binding.Bindings.provider
                import org.kodein.di.inara.Binding.Bindings.value

                @DIModule
                interface ServerModule { val server: String; val port: Int }

                @DIModule
                interface AppModule : ServerModule { val name: String }

                object Harness {
                    @JvmStatic
                    fun run(): Array<Any?> {
                        val app = AppModule(server = value("s"), port = value(80), name = value("app"))
                        val copied: AppModule = app.copyAppModule(server = provider { "${'$'}name:${'$'}port" })
                        val shadowed: AppModule = app.shadowAppModule(port = value(8080))
                        val asParent: ServerModule = app.copyServerModule(server = value("p"))
                        return arrayOf(copied.server, shadowed.port, asParent.server)
                    }
                }
                """
            ),
            "sample.copyinherited",
        )

        assertEquals("app:80", results[0])
        assertEquals(8080, results[1])
        assertEquals("p", results[2])
    }

    @Test
    fun membersNamedCopyAndShadow_areAllowed() {
        val results = runHarness(
            SourceFile.kotlin(
                "Members.kt",
                """
                package sample.copymembers

                import org.kodein.di.inara.DIModule
                import org.kodein.di.inara.Binding.Bindings.provider
                import org.kodein.di.inara.Binding.Bindings.value

                @DIModule
                interface DocumentModule {
                    val copy: String
                    fun shadow(): String
                }

                object Harness {
                    @JvmStatic
                    fun run(): Array<Any?> {
                        val module = DocumentModule(copy = value("original"), shadow = provider { "${'$'}copy-shade" })
                        val copied = module.copyDocumentModule(copy = value("copied"))
                        val shadowed = module.shadowDocumentModule(shadow = provider { "dark" })
                        return arrayOf(module.copy, module.shadow(), copied.copy, copied.shadow(), shadowed.copy, shadowed.shadow())
                    }
                }
                """
            ),
            "sample.copymembers",
        )

        assertEquals(listOf("original", "original-shade", "copied", "copied-shade", "original", "dark"), results.toList())
    }

    @Test
    fun ancestorCopy_ofAGeneratedChild_copiesTheWholeChild() {
        val results = runHarness(
            SourceFile.kotlin(
                "AncestorCopy.kt",
                """
                package sample.ancestorcopy

                import org.kodein.di.inara.DIModule
                import org.kodein.di.inara.Binding.Bindings.single
                import org.kodein.di.inara.Binding.Bindings.value

                @DIModule
                interface NetworkModule {
                    val baseUrl: String
                    val client: Any
                }

                @DIModule
                interface WebModule : NetworkModule {
                    val socket: String
                }

                object Harness {
                    @JvmStatic
                    fun run(): Array<Any?> {
                        val web = WebModule(
                            baseUrl = value("prod"),
                            client = single { Any() },
                            socket = single { "ws:${'$'}baseUrl" },
                        )
                        val client = web.client
                        val socket = web.socket
                        val copy: NetworkModule = web.copyNetworkModule(baseUrl = value("test"))
                        return arrayOf(
                            copy is WebModule, copy.baseUrl, copy.client === client,
                            (copy as WebModule).socket, web.socket === socket, web.baseUrl,
                        )
                    }
                }
                """
            ),
            "sample.ancestorcopy",
        )

        // [0] the copy is a WebModule: the only module the WebModule's bindings can run in
        // [1] the override applies
        // [2] the copy builds its own single
        // [3] a member of the child only, copied, sees the override
        // [4, 5] the original is untouched
        assertEquals(listOf<Any?>(true, "test", false, "ws:test", true, "prod"), results.toList())
    }

    @Test
    fun handWrittenModule_cannotBeCopied() {
        val results = runHarness(
            SourceFile.kotlin(
                "HandWritten.kt",
                """
                package sample.handwritten

                import org.kodein.di.inara.DIModule
                import org.kodein.di.inara.Binding.Bindings.value

                @DIModule
                interface NetworkModule {
                    val baseUrl: String
                }

                object ManualNetworkModule : NetworkModule {
                    override val baseUrl: String get() = "manual"
                }

                object Harness {
                    @JvmStatic
                    fun run(): Array<Any?> {
                        val noArg = runCatching { ManualNetworkModule.copyNetworkModule() }.exceptionOrNull()
                        val override = runCatching { ManualNetworkModule.copyNetworkModule(baseUrl = value("x")) }.exceptionOrNull()
                        val shadowed = ManualNetworkModule.shadowNetworkModule(baseUrl = value("x"))
                        return arrayOf(noArg?.let { it::class.simpleName }, noArg?.message, override?.let { it::class.simpleName }, shadowed.baseUrl)
                    }
                }
                """
            ),
            "sample.handwritten",
        )

        assertEquals("IllegalStateException", results[0])
        assertEquals(
            "ManualNetworkModule was not generated by Inara: it cannot be copied as a NetworkModule. " +
                "Use shadowNetworkModule instead, which reads its members without copying them.",
            results[1],
        )
        assertEquals("IllegalStateException", results[2])
        assertEquals("x", results[3])
    }

    /**
     * A member that a module redeclares - with a narrower type, through a plain supertype that gives it
     * its own arguments class, or without the default body a `null` stands for - takes a binding that an
     * ancestor's copy function parameter does not fit: through that function, it can only be copied.
     */
    @Test
    fun redeclaredMember_canOnlyBeCopiedThroughAnAncestorsCopy() {
        val source = SourceFile.kotlin(
            "Redeclared.kt",
            """
            package sample.redeclared

            import org.kodein.di.inara.DIModule
            import org.kodein.di.inara.Binding.Bindings.factory
            import org.kodein.di.inara.Binding.Bindings.provider
            import org.kodein.di.inara.Binding.Bindings.single
            import org.kodein.di.inara.Binding.Bindings.value

            @DIModule
            interface BaseModule {
                val value: Any
                fun greet(): String = "hi"
                fun sum(a: Int, b: Int): Int
                val label: String
            }

            interface Redeclaring : BaseModule {
                override val value: String
                abstract override fun greet(): String
            }

            @DIModule
            interface LeafModule : Redeclaring

            object Harness {
                @JvmStatic
                fun run(): Array<Any?> {
                    val leaf = LeafModule(
                        value = single { "v" },
                        greet = provider { "hello" },
                        sum = factory { it.a + it.b },
                        label = value("leaf"),
                    )
                    val copied = leaf.copyBaseModule(label = value("copied"))
                    fun failure(block: () -> Unit) = runCatching(block).exceptionOrNull()?.message
                    return arrayOf(
                        copied is LeafModule, copied.label, copied.value, copied.greet(), copied.sum(1, 2),
                        failure { leaf.copyBaseModule(value = value(42)) },
                        failure { leaf.copyBaseModule(greet = null) },
                        failure { leaf.copyBaseModule(sum = factory { 0 }) },
                    )
                }
            }
            """
        )
        val compilation = compile(source)
        assertEquals(ExitCode.OK, compilation.exitCode, compilation.messages)
        val generated = compilation.generatedSource("sample/redeclared", "InaraLeafModule.kt")
        assertTrue("BindingImpls.requireCopy(`value`, \"value\", \"copyBaseModule\", \"LeafModule\", \"copyLeafModule\")" in generated, generated)
        assertTrue("BindingImpls.requireCopy(greet, \"greet\", \"copyBaseModule\", \"LeafModule\", \"copyLeafModule\")" in generated, generated)
        assertTrue("BindingImpls.requireCopy(sum, \"sum\", \"copyBaseModule\", \"LeafModule\", \"copyLeafModule\")" in generated, generated)
        assertTrue("BindingImpls.requireCopy(label" !in generated, generated)

        val harnessClass = compilation.classLoader.loadClass("sample.redeclared.Harness")
        @Suppress("UNCHECKED_CAST")
        val results = harnessClass.getMethod("run").invoke(null) as Array<Any?>
        assertEquals(listOf<Any?>(true, "copied", "v", "hello", 3), results.take(5))
        for ((index, member) in listOf("value", "greet", "sum").withIndex()) {
            assertEquals(
                "copyBaseModule cannot override '$member' on a LeafModule, which redeclares it: use copyLeafModule instead.",
                results[5 + index],
            )
        }
    }
}
