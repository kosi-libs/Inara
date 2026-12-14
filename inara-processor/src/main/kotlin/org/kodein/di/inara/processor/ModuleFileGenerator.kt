package org.kodein.di.inara.processor

import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Visibility
import com.squareup.kotlinpoet.ANY
import com.squareup.kotlinpoet.AnnotationSpec
import com.squareup.kotlinpoet.BOOLEAN
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.ParameterSpec
import com.squareup.kotlinpoet.ParameterizedTypeName
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.LambdaTypeName
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.STAR
import com.squareup.kotlinpoet.STRING
import com.squareup.kotlinpoet.TypeName
import com.squareup.kotlinpoet.TypeSpec
import com.squareup.kotlinpoet.TypeVariableName
import com.squareup.kotlinpoet.UNIT
import com.squareup.kotlinpoet.WildcardTypeName
import com.squareup.kotlinpoet.joinToCode
import com.squareup.kotlinpoet.ksp.addOriginatingKSFile
import com.squareup.kotlinpoet.ksp.toTypeName

private val BINDING = ClassName("org.kodein.di.inara", "Binding")
private val SUSPEND_BINDING = ClassName("org.kodein.di.inara", "SuspendBinding")
private val BINDING_IMPLS = ClassName("org.kodein.di.inara", "BindingImpls")
private val SUSPEND_BINDING_IMPLS = ClassName("org.kodein.di.inara", "SuspendBindingImpls")
private val BINDING_IMPLS_SHADOW_DELEGATE = BINDING_IMPLS.nestedClass("ShadowDelegate")
private val SUSPEND_BINDING_IMPLS_SHADOW_DELEGATE = SUSPEND_BINDING_IMPLS.nestedClass("SuspendShadowDelegate")
private val BINDING_IMPLS_PARENT_DELEGATE = BINDING_IMPLS.nestedClass("ParentDelegate")
private val SUSPEND_BINDING_IMPLS_PARENT_DELEGATE = SUSPEND_BINDING_IMPLS.nestedClass("SuspendParentDelegate")
private val BINDING_IMPLS_COPY = BINDING_IMPLS.nestedClass("Copy")
private val SUSPEND_BINDING_IMPLS_COPY = SUSPEND_BINDING_IMPLS.nestedClass("Copy")
private val INTERNAL_INARA_GENERATION = ClassName("org.kodein.di.inara", "InternalInaraGeneration")
private val INARA_SETS = ClassName("org.kodein.di.inara", "InaraSets")
private val INARA_GENERATED = ClassName("org.kodein.di.inara", "InaraGenerated")
private val INARA_SIGNATURES = ClassName("org.kodein.di.inara", "InaraSignatures")

/** `@file:OptIn(InternalInaraGeneration::class)` - added to every generated file so its `Inara<Module>`
 * class, and every delegate it builds, need no further opt-in. */
private val FILE_OPT_IN_INTERNAL_INARA_GENERATION: AnnotationSpec = AnnotationSpec.builder(ClassName("kotlin", "OptIn"))
    .addMember("%T::class", INTERNAL_INARA_GENERATION)
    .useSiteTarget(AnnotationSpec.UseSiteTarget.FILE)
    .build()

private val ARRAY = ClassName("kotlin", "Array")
private val SET = ClassName("kotlin.collections", "Set")

/** Every Kotlin type with a dedicated primitive array type - a non-nullable vararg of one of these
 * uses it (`IntArray`, ...) instead of `Array<out T>`. Also read by `DIFactoryModel.kt` to decide
 * whether a `@DIFactory` `with` type can be passed to a candidate member's vararg parameter. */
internal val PRIMITIVE_ARRAYS: Map<String, ClassName> = mapOf(
    "kotlin.Boolean" to ClassName("kotlin", "BooleanArray"),
    "kotlin.Byte" to ClassName("kotlin", "ByteArray"),
    "kotlin.Char" to ClassName("kotlin", "CharArray"),
    "kotlin.Double" to ClassName("kotlin", "DoubleArray"),
    "kotlin.Float" to ClassName("kotlin", "FloatArray"),
    "kotlin.Int" to ClassName("kotlin", "IntArray"),
    "kotlin.Long" to ClassName("kotlin", "LongArray"),
    "kotlin.Short" to ClassName("kotlin", "ShortArray"),
    "kotlin.UByte" to ClassName("kotlin", "UByteArray"),
    "kotlin.UInt" to ClassName("kotlin", "UIntArray"),
    "kotlin.ULong" to ClassName("kotlin", "ULongArray"),
    "kotlin.UShort" to ClassName("kotlin", "UShortArray"),
)

/**
 * The type of a vararg parameter as seen inside the function body (and used as a `Binding`
 * argument type / data class field type): a dedicated primitive array for a non-nullable primitive
 * element type, `Array<out ElementType>` otherwise. KSP has no direct way to ask for this - a
 * vararg parameter's own `type` is the *element* type, per Kotlin's declaration model.
 */
private fun varargArrayTypeName(elementType: KSType): TypeName {
    if (!elementType.isMarkedNullable) {
        PRIMITIVE_ARRAYS[elementType.declaration.qualifiedName?.asString()]?.let { return it }
    }
    return ARRAY.parameterizedBy(WildcardTypeName.producerOf(elementType.toTypeName()))
}

/** True for `Array<out ...>` or one of [PRIMITIVE_ARRAYS] - used to decide whether a generated data
 * class needs `@Suppress("ArrayInDataClass")`. */
private fun isArrayTypeName(typeName: TypeName): Boolean = when (typeName) {
    is ParameterizedTypeName -> typeName.rawType == ARRAY
    is ClassName -> typeName in PRIMITIVE_ARRAYS.values
    else -> false
}

/**
 * Renders [this] using simple (unqualified) names - `List<String>` rather than
 * `kotlin.collections.List<kotlin.String>`. The processor's human-readable type renderer: it feeds
 * the debug `toString()` header line built by [memberSignature] and also the `@DIFactory`
 * diagnostics in `DIFactoryModel.kt` that quote a signature back to the user. Mirrors the simple
 * names a binding's own `toString()` already shows via `KClass.simpleName` (see
 * `Bindings.kt`/`SuspendBindings.kt`).
 */
internal fun TypeName.simpleString(): String {
    val base = when (this) {
        is ClassName -> simpleNames.joinToString(".")
        is ParameterizedTypeName -> "${rawType.simpleString()}<${typeArguments.joinToString(", ") { it.simpleString() }}>"
        is WildcardTypeName -> when {
            inTypes.size == 1 -> "in ${inTypes[0].simpleString()}"
            outTypes == STAR.outTypes -> "*"
            else -> "out ${outTypes[0].simpleString()}"
        }
        is LambdaTypeName -> buildString {
            if (isSuspending) append("suspend ")
            receiver?.let { append(it.simpleString()); append(".") }
            append('(')
            append(parameters.joinToString(", ") { it.type.simpleString() })
            append(") -> ")
            append(returnType.simpleString())
        }
        is TypeVariableName -> name
        else -> toString()
    }
    return if (isNullable && this !is LambdaTypeName) "$base?" else base
}

/**
 * The literal member-signature text shown left of `=>` in the debug `toString()` [buildToStringFunction]
 * generates - e.g. `val baseUrl: String` or `suspend fun loadKeyed(key: String): Service`. A
 * parameter's declared default value is never reproduced - KSP doesn't expose the expression (the
 * same limitation [buildArgsContainerType] documents), so `both(vararg ids: Int, flag: Boolean =
 * false)` renders as `fun both(vararg ids: Int, flag: Boolean): String`.
 */
private fun memberSignature(member: MemberModel): String {
    val returnTypeString = member.returnType.toTypeName().simpleString()
    if (!member.isFunction) return "val ${member.name}: $returnTypeString"
    val params = member.parameters.joinToString(", ") { p ->
        val prefix = if (p.isVararg) "vararg " else ""
        "$prefix${p.name}: ${p.type.toTypeName().simpleString()}"
    }
    val suspendPrefix = if (member.isSuspend) "suspend " else ""
    return "${suspendPrefix}fun ${member.name}($params): $returnTypeString"
}

/**
 * The debug `override fun toString()` emitted on the `Inara<Module>` class (see [buildModuleType]):
 * one line per member in [members], each showing [memberSignature] followed by `=> ` and the
 * current `toString()` of the binding backing it - `[default]` when a default-body member's binding
 * is `null` (its interface's own default body runs instead), matching the `[delegated to ...]` marker
 * delegates (`BindingImpls.ShadowDelegate`, `BindingImpls.ParentDelegate`, ...) already use for "no real binding
 * here". [builderName] (the module interface's own simple name) is used as the header, not the
 * generated class name.
 */
private fun buildToStringFunction(builderName: String, members: List<MemberModel>): FunSpec {
    val expression = if (members.isEmpty()) {
        CodeBlock.of("%S", "module $builderName {}")
    } else {
        val body = CodeBlock.builder().add("%S", "module $builderName {\n")
        for (member in members) {
            val bindingPropertyName = "${member.name}Binding"
            body.add(" +\n    %S + ", "    ${memberSignature(member)} => ")
            if (member.hasDefaultImplementation) {
                body.add("(%N ?: %S)", bindingPropertyName, "[default]")
            } else {
                body.add("%N", bindingPropertyName)
            }
            body.add(" + %S", "\n")
        }
        body.add(" +\n    %S", "}")
        body.build()
    }
    return FunSpec.builder("toString")
        .addModifiers(KModifier.OVERRIDE)
        .returns(STRING)
        .addStatement("return %L", expression)
        .build()
}

/**
 * The `Binding`/`SuspendBinding` argument type (`A`) of [member]: `Unit` for no parameters, a
 * single parameter's own type (the vararg array type if it's a vararg), or - for two or more
 * parameters, vararg included - its generated arguments data class (see
 * [MemberModel.argsClassName]), shared by every module reaching the member.
 */
private fun argsTypeNameOf(member: MemberModel): TypeName = when {
    member.parameters.isEmpty() -> UNIT
    member.parameters.size == 1 -> member.parameters[0].let { p ->
        if (p.isVararg) varargArrayTypeName(p.type) else p.type.toTypeName()
    }
    else -> checkNotNull(member.argsClassName) { "No arguments class for '${member.name}'" }
}

/**
 * The `Binding`/`SuspendBinding` type of [member], parameterized on [moduleClassName].
 *
 * [nullable] defaults to [MemberModel.hasDefaultImplementation] - a parameter (whether on a builder
 * function or on a `copy<Module>` function, see [buildMemberOverrideCopyFunction]) is nullable exactly when
 * the member has a default body, `null` meaning "run that default body". A member with no default
 * implementation has no such optional case, so its parameter is never nullable.
 */
private fun bindingTypeOf(
    moduleClassName: ClassName,
    member: MemberModel,
    nullable: Boolean = member.hasDefaultImplementation,
): TypeName {
    val argTypeName = argsTypeNameOf(member)
    val returnTypeName = member.returnType.toTypeName()
    val bindingClass = if (member.isSuspend) SUSPEND_BINDING else BINDING
    val bindingType = bindingClass.parameterizedBy(moduleClassName, argTypeName, returnTypeName)
    return if (nullable) bindingType.copy(nullable = true) else bindingType
}

/**
 * A binding that reads [member]'s *current* value off [receiver] on every `get`:
 * - `BindingImpls.ShadowDelegate(<receiver>::class) { <receiver>.<member>(…) }` without [parentName] -
 *   the default of every shadow function's parameter (see [buildMemberShadowFunction]), deliberately
 *   even for the generated implementation; a copy of the shadow keeps reading [receiver].
 * - `BindingImpls.ParentDelegate(<receiver>::class, "<Parent>") { <receiver>.<member>(…) }` with the
 *   [parentName] of the parent [receiver] is - for a parent that is not the generated implementation of
 *   its own module, whose binding cannot be shared (see [parentBindingCode]); it cannot be copied.
 *
 * `SuspendBindingImpls.SuspendShadowDelegate` / `SuspendParentDelegate` for a `suspend` member.
 * [receiver]'s own runtime class is passed through so the delegate's `toString()` can name it
 * (`[delegated to ManualModule]`).
 *
 * A named argument assigns straight into a vararg parameter, no spread operator needed (using one
 * is flagged as redundant) - so a lone vararg parameter, and every parameter of a multi-parameter
 * member (vararg or not, matching each field's name on the generated arguments data class), is
 * passed named. A lone non-vararg parameter stays positional.
 */
private fun delegateBindingCode(member: MemberModel, receiver: CodeBlock, parentName: String? = null): CodeBlock {
    val delegateClass = when {
        parentName == null -> if (member.isSuspend) SUSPEND_BINDING_IMPLS_SHADOW_DELEGATE else BINDING_IMPLS_SHADOW_DELEGATE
        else -> if (member.isSuspend) SUSPEND_BINDING_IMPLS_PARENT_DELEGATE else BINDING_IMPLS_PARENT_DELEGATE
    }
    val accessCode = when {
        !member.isFunction -> CodeBlock.of("%L.%N", receiver, member.name)
        member.parameters.isEmpty() -> CodeBlock.of("%L.%N()", receiver, member.name)
        member.parameters.size == 1 && !member.parameters[0].isVararg -> CodeBlock.of("%L.%N(it)", receiver, member.name)
        member.parameters.size == 1 -> member.parameters[0].let { p ->
            CodeBlock.of("%L.%N(%N = it)", receiver, member.name, p.name)
        }
        else -> CodeBlock.of(
            "%L.%N(%L)",
            receiver, member.name,
            member.parameters.map { p -> CodeBlock.of("%N = it.%N", p.name, p.name) }.joinToCode(", "),
        )
    }
    return if (parentName == null) {
        CodeBlock.of("%T(%L::class) { %L }", delegateClass, receiver, accessCode)
    } else {
        CodeBlock.of("%T(%L::class, %S) { %L }", delegateClass, receiver, parentName, accessCode)
    }
}

/**
 * `BindingImpls.copyOf(<bindingCode>)` (`SuspendBindingImpls.copyOf` for a `suspend` member): a copy
 * of the binding with its own, unbuilt state, so a copied module never shares a `single` /
 * `weakSingle` / `multiplex` with the module it came from.
 */
private fun copiedBindingCode(member: MemberModel, bindingCode: CodeBlock): CodeBlock =
    CodeBlock.of("%T.copyOf(%L)", if (member.isSuspend) SUSPEND_BINDING_IMPLS else BINDING_IMPLS, bindingCode)

/** `BindingImpls.Copy` (`SuspendBindingImpls.Copy` for a `suspend` member): "a copy of the binding
 * the module holds for this member", the default of every copy function parameter. */
private fun copyMarkerCode(member: MemberModel): CodeBlock =
    CodeBlock.of("%T", if (member.isSuspend) SUSPEND_BINDING_IMPLS_COPY else BINDING_IMPLS_COPY)

/** The function of the copy interface of [model] (see [copyMemberFunctionName]). */
private fun copyMemberFunctionNameOf(model: ModuleModel): String =
    copyMemberFunctionName(model.moduleClassName.packageName, model.generatedBaseName)

/** The copy interface (see [copyInterfaceNameOf]) of [model]. */
private fun copyInterfaceOf(model: ModuleModel): ClassName =
    copyInterfaceNameOf(model.moduleClassName.packageName, model.generatedBaseName)

/** `(this as? Inara<Module>Copy ?: BindingImpls.notCopyable(this, "<Module>"))`: the receiver of a copy
 * function, as the copy interface of [model] - a module that was not generated by Inara has no
 * bindings to copy, and is reported rather than silently read through delegates. */
private fun copyableReceiverCode(model: ModuleModel): CodeBlock =
    CodeBlock.of("(this as? %T ?: %T.notCopyable(this, %S))", copyInterfaceOf(model), BINDING_IMPLS, model.simpleName)

/**
 * The binding for an inherited [member] sourced from the instance [parentParam] of its [parent]: the
 * `<member>Binding` property read off the parent's generated implementation when the instance is
 * exactly that, otherwise a `ParentDelegate` that forwards to `parentParam.<member>(...)` (see
 * [delegateBindingCode]) - a hand-written parent, or a module extending the parent, whose bindings
 * are typed on another module. A member with 2+ parameters needs no special case: its arguments class
 * is the one of the module introducing it (see [MemberModel.argsClassName]), shared by the parent and
 * the child alike.
 *
 * With [copied], the binding read off the parent is a copy (see [copiedBindingCode]) - the
 * parent-swapping `copy<Module>` gives the new module its own state - rather than shared with the parent as
 * in the composed builder. A `ParentDelegate` cannot be copied: such a parent makes the copy throw.
 */
private fun parentBindingCode(
    member: MemberModel,
    parentParam: String,
    parent: ParentModel,
    copied: Boolean = false,
): CodeBlock {
    val delegate = delegateBindingCode(member, CodeBlock.of("%N", parentParam), parent.moduleClassName.simpleName)
    val stored = CodeBlock.of("%N.%N", parentParam, "${member.name}Binding")
    val binding = CodeBlock.of("if (%N is %T) %L else %L", parentParam, parent.generatedClassName, stored, delegate)
    return if (copied) copiedBindingCode(member, binding) else binding
}

/**
 * Emits the implementation class, builder function(s), and `copy<Module>` / `shadow<Module>`
 * function(s) for [model], as described on `@DIModule`.
 *
 * Every module - `@DIModule(composed = true)` or not - gets exactly one `Inara<Module>`
 * implementation and one `<Module>(...)` builder taking a `Binding` (`SuspendBinding` for a
 * `suspend` member) per member in the consolidated interface, inherited members included, each
 * parameterized on this (leaf) module type - so any provider/factory/single body can reach any
 * member, inherited or not, through its receiver.
 *
 * A `@DIModule(composed = true)` interface additionally gets a second `<Module>(...)` builder
 * overload (see [buildComposedBuilderFunction]) taking one already-built parent module instance per
 * `@DIModule` parent plus a binding per own/plain-supertype member: it constructs the *same*
 * `Inara<Module>`, reading each inherited member's binding straight off the parent instance
 * (`Binding<M, A, T>` is contravariant in `M`, so a `Binding<Parent, …>` fits a `Binding<Child, …>`
 * slot). A parent that isn't the generated implementation - a hand-written one - falls back to a
 * `BindingImpls.ParentDelegate` over the instance (see [parentBindingCode]). A partial parent is taken as
 * its `<Parent>Part` instead, whose bindings are copied rather than shared (see [partBindingCode]).
 *
 * A member with a default implementation (see [MemberModel.hasDefaultImplementation]) gets a
 * nullable `Binding`/`SuspendBinding` that defaults to `null` in the builder function: `null` keeps
 * the interface's own default body, any other value overrides it.
 *
 * A function with more than one parameter (vararg included) has its arguments wrapped into a
 * generated `<Module>BindingArguments.<Name>` data class - see [buildArgsContainerType]. Only the
 * module introducing the member generates it - itself for an own or plain-supertype member - and
 * every module inheriting it from a `@DIModule` parent reuses it (see [MemberModel.argsClassName]),
 * so the parent's binding fits the child's slot as it is.
 *
 * A partial module (see [ModuleModel.isPartial]) additionally gets its `<Module>Part` class - see
 * [buildPartType].
 *
 * Every module exposes the hash of its [ModuleModel.signature] (see [buildSignatureProperty]), and its
 * `Inara<Module>` class records the signatures of its library ancestors in `@InaraGenerated`, which
 * the processor of a module extending it reads (see [checkReadModulesUpToDate]). When it has library
 * ancestors, it checks at startup that they are still those it was compiled against (see
 * [buildSignatureCheck]).
 *
 * See [buildCopyFunctions], [buildShadowFunctions] and [buildSetFunctions] for the
 * `copy<Module>`, `shadow<Module>` and `setOf<Annotation>` function(s) appended after these.
 */
internal fun generateModuleFile(model: ModuleModel): FileSpec {
    val moduleClassName = model.moduleClassName
    val generatedClassName = inaraName(model.generatedBaseName)
    val argsClassName = argsContainerClassNameOf(moduleClassName.packageName, model.generatedBaseName)

    val originatingFiles: List<KSFile> =
        listOfNotNull(model.declaration.containingFile) + model.ancestorDeclarations.mapNotNull { it.containingFile }

    val fileBuilder = FileSpec.builder(moduleClassName.packageName, generatedClassName)
        .addAnnotation(FILE_OPT_IN_INTERNAL_INARA_GENERATION)

    buildArgsContainerType(argsClassName, model.visibility, model.allMembers, originatingFiles)?.let { fileBuilder.addType(it) }

    val (typeSpec, builderFun) = buildModuleType(
        generatedClassName = generatedClassName,
        builderName = model.simpleName,
        moduleClassName = moduleClassName,
        visibility = model.visibility,
        members = model.allMembers,
        sets = model.sets,
        originatingFiles = originatingFiles,
    )
    val checkFunction = signatureCheckFunctionOf(model)
    val classSpec = typeSpec.toBuilder()
        .addAnnotation(inaraGeneratedAnnotation(model))
        .apply { if (checkFunction != null) addInitializerBlock(CodeBlock.of("%N()\n", checkFunction)) }
        .addSuperinterface(copyInterfaceOf(model))
        .addFunction(buildOwnCopyImplementation(model, generatedClassName))
        .apply { for (ancestor in model.diModuleAncestors) addFunction(buildAncestorCopyImplementation(model, ancestor)) }
        .build()
    fileBuilder.addType(buildCopyInterface(model, originatingFiles))
    fileBuilder.addType(classSpec).addFunction(builderFun)
    fileBuilder.addProperty(buildSignatureProperty(model))
    buildSignatureCheck(model)?.let { (flag, function) -> fileBuilder.addProperty(flag).addFunction(function) }

    if (model.isComposed) {
        fileBuilder.addFunction(buildComposedBuilderFunction(model, generatedClassName))
    }

    if (model.isPartial) {
        fileBuilder.addType(buildPartType(model, originatingFiles))
    }

    for (copyFun in buildCopyFunctions(model)) {
        fileBuilder.addFunction(copyFun)
    }

    for (shadowFun in buildShadowFunctions(model)) {
        fileBuilder.addFunction(shadowFun)
    }

    for (setFun in buildSetFunctions(model)) {
        fileBuilder.addFunction(setFun)
    }

    return fileBuilder.build()
}

/**
 * The `<Module>BindingArguments` container for every member in [members] with more than one
 * parameter: a `private constructor()` namespace class (never instantiated itself) holding one
 * `data class` per such member, named after the member capitalized (see
 * [MemberModel.argsClassSimpleName]), one field per parameter in declaration order (the array type
 * for a vararg one, see [varargArrayTypeName]) - with no default value, since KSP doesn't expose a
 * parameter's default-value expression to reproduce here. `@Suppress("ArrayInDataClass")` is added
 * only when at least one field is array-typed. Returns `null` when no member qualifies, so the
 * caller adds nothing to the file.
 *
 * The container mirrors the module's [visibility], like the implementation class and every builder /
 * copy function - an `internal` module's data classes wrap the module's own member parameter types, which
 * may themselves be `internal`, so a `public` container would fail to compile.
 */
private fun buildArgsContainerType(argsClassName: ClassName, visibility: Visibility, members: List<MemberModel>, originatingFiles: List<KSFile>): TypeSpec? {
    val multiParamMembers = members.filter { it.argsClassName?.enclosingClassName() == argsClassName }
    if (multiParamMembers.isEmpty()) return null

    val containerBuilder = TypeSpec.classBuilder(argsClassName)
        .apply { if (visibility == Visibility.INTERNAL) addModifiers(KModifier.INTERNAL) }
        .primaryConstructor(FunSpec.constructorBuilder().addModifiers(KModifier.PRIVATE).build())
    for (file in originatingFiles) {
        containerBuilder.addOriginatingKSFile(file)
    }

    for (member in multiParamMembers) {
        val dataClassBuilder = TypeSpec.classBuilder(member.argsClassSimpleName()).addModifiers(KModifier.DATA)
        val ctor = FunSpec.constructorBuilder()
        var hasArrayField = false
        for (param in member.parameters) {
            val fieldType = if (param.isVararg) varargArrayTypeName(param.type) else param.type.toTypeName()
            if (isArrayTypeName(fieldType)) hasArrayField = true
            ctor.addParameter(param.name, fieldType)
            dataClassBuilder.addProperty(PropertySpec.builder(param.name, fieldType).initializer(param.name).build())
        }
        dataClassBuilder.primaryConstructor(ctor.build())
        if (hasArrayField) {
            dataClassBuilder.addAnnotation(
                AnnotationSpec.builder(ClassName("kotlin", "Suppress")).addMember("%S", "ArrayInDataClass").build()
            )
        }
        containerBuilder.addType(dataClassBuilder.build())
    }

    return containerBuilder.build()
}

/**
 * Builds the `Inara<Module>` implementation class and its matching [builderName] builder
 * function: one `Binding`/`SuspendBinding` parameter per member in [members] (which is always
 * [ModuleModel.allMembers], inherited members included).
 *
 * The class mirrors the module interface's own [visibility] (`internal` interface -> `internal`
 * class, so it can't expose a less-visible supertype) and is marked `@InternalInaraGeneration`: a
 * `@RequiresOptIn` signal that it exists only to support generated code - a composed child's
 * generated file reads its `<member>Binding` properties off a smart-cast instance, and the copy
 * functions call its `inaraCopy_<package>_<Module>` functions (see [buildCopyInterface]). Every builder
 * / copy function is still typed on the module interface.
 */
private fun buildModuleType(
    generatedClassName: String,
    builderName: String,
    moduleClassName: ClassName,
    visibility: Visibility,
    members: List<MemberModel>,
    sets: List<SetModel>,
    originatingFiles: List<KSFile>,
): Pair<TypeSpec, FunSpec> {
    fun bindingTypeOf(member: MemberModel): TypeName = bindingTypeOf(moduleClassName, member)

    val classBuilder = TypeSpec.classBuilder(generatedClassName)
        .apply { if (visibility == Visibility.INTERNAL) addModifiers(KModifier.INTERNAL) }
        .addAnnotation(INTERNAL_INARA_GENERATION)
    for (file in originatingFiles) {
        classBuilder.addOriginatingKSFile(file)
    }
    val constructorBuilder = FunSpec.constructorBuilder()

    for (member in members) {
        val bindingParamName = "${member.name}Binding"
        val bindingType = bindingTypeOf(member)

        constructorBuilder.addParameter(bindingParamName, bindingType)
        classBuilder.addProperty(
            PropertySpec.builder(bindingParamName, bindingType)
                .initializer(bindingParamName)
                .build()
        )

        if (member.isFunction) {
            val funBuilder = FunSpec.builder(member.name)
                .addModifiers(KModifier.OVERRIDE)
                .returns(member.returnType.toTypeName())
            if (member.isSuspend) {
                funBuilder.addModifiers(KModifier.SUSPEND)
            }
            for (param in member.parameters) {
                funBuilder.addParameter(
                    ParameterSpec.builder(param.name, param.type.toTypeName())
                        .apply { if (param.isVararg) addModifiers(KModifier.VARARG) }
                        .build()
                )
            }
            val argCode: CodeBlock = when {
                member.parameters.isEmpty() -> CodeBlock.of("Unit")
                member.parameters.size == 1 -> CodeBlock.of("%N", member.parameters[0].name)
                else -> CodeBlock.of(
                    "%T(%L)",
                    argsTypeNameOf(member),
                    member.parameters.map { CodeBlock.of("%N", it.name) }.joinToCode(", "),
                )
            }
            if (member.hasDefaultImplementation) {
                // A lone non-vararg parameter stays positional, matching the override's own single
                // parameter; everything else - a lone vararg parameter, or two or more parameters
                // of any kind - is named, since the override's parameter names are guaranteed to
                // match the interface's declaration exactly and naming is always valid regardless
                // of a vararg's position in the list.
                val defaultArgsCode: CodeBlock = when {
                    member.parameters.isEmpty() -> CodeBlock.of("")
                    member.parameters.size == 1 && !member.parameters[0].isVararg -> CodeBlock.of("%N", member.parameters[0].name)
                    member.parameters.size == 1 -> member.parameters[0].let { CodeBlock.of("%N = %N", it.name, it.name) }
                    else -> member.parameters.map { CodeBlock.of("%N = %N", it.name, it.name) }.joinToCode(", ")
                }
                funBuilder.addStatement(
                    "return if (this.%N == null) super<%T>.%N(%L) else this.%N.get(this, %L)",
                    bindingParamName, moduleClassName, member.name, defaultArgsCode, bindingParamName, argCode,
                )
            } else {
                funBuilder.addStatement("return this.%N.get(this, %L)", bindingParamName, argCode)
            }
            classBuilder.addFunction(funBuilder.build())
        } else {
            val getterBuilder = FunSpec.getterBuilder()
            if (member.hasDefaultImplementation) {
                getterBuilder.addStatement(
                    "return if (this.%N == null) super<%T>.%N else this.%N.get(this, Unit)",
                    bindingParamName, moduleClassName, member.name, bindingParamName,
                )
            } else {
                getterBuilder.addStatement("return this.%N.get(this, Unit)", bindingParamName)
            }
            classBuilder.addProperty(
                PropertySpec.builder(member.name, member.returnType.toTypeName())
                    .addModifiers(KModifier.OVERRIDE)
                    .getter(getterBuilder.build())
                    .build()
            )
        }
    }
    classBuilder.primaryConstructor(constructorBuilder.build())
    classBuilder.addSuperinterface(moduleClassName)

    if (sets.isNotEmpty()) {
        classBuilder.addSuperinterface(INARA_SETS)
        for (file in sets.flatMap { it.originatingFiles }.distinct()) {
            classBuilder.addOriginatingKSFile(file)
        }
        sets.filterNot { it.isSuspend }.takeIf { it.isNotEmpty() }?.let { classBuilder.addFunction(buildSetLookupFunction("inaraSetOf", it)) }
        sets.filter { it.isSuspend }.takeIf { it.isNotEmpty() }?.let { classBuilder.addFunction(buildSetLookupFunction("inaraSuspendSetOf", it)) }
    }

    // A @DIModule interface may itself declare a zero-arg `toString(): String` (abstract or
    // defaulted) - the loop above already generated an override backed by a `toStringBinding` for
    // it, so the debug one below is skipped rather than emitting a second, non-compiling override.
    if (members.none { it.isFunction && it.name == "toString" && it.parameters.isEmpty() }) {
        classBuilder.addFunction(buildToStringFunction(builderName, members))
    }

    val builderFun = FunSpec.builder(builderName)
        .returns(moduleClassName)
    if (visibility == Visibility.INTERNAL) {
        builderFun.addModifiers(KModifier.INTERNAL)
    }

    val callCode = CodeBlock.builder()
        .add("return %N(\n", generatedClassName)
        .indent()
        .apply {
            for (member in members) {
                addStatement("%N = %N,", "${member.name}Binding", member.name)
            }
        }
        .unindent()
        .add(")\n")
        .build()
    builderFun.addCode(callCode)

    for (member in members) {
        val paramBuilder = ParameterSpec.builder(member.name, bindingTypeOf(member))
        if (member.hasDefaultImplementation) {
            paramBuilder.defaultValue("null")
        }
        builderFun.addParameter(paramBuilder.build())
    }

    return classBuilder.build() to builderFun.build()
}

/**
 * The second `<Module>(...)` builder overload for a `@DIModule(composed = true)` interface: one
 * already-built parent per `@DIModule` parent - its `<Parent>Part` for a partial one, the module
 * instance otherwise - then one binding per own / plain-supertype member (a default-impl member's
 * defaults to `null`). It constructs the same `Inara<Module>` as the full builder - each inherited
 * member's binding pulled off its parent instance via [parentBindingCode] (contravariant
 * `Binding<in M>` lets a `Binding<Parent, …>` fill a `Binding<Child, …>` slot; a hand-written parent
 * falls back to a `BindingImpls.ParentDelegate`), or copied out of its parent's `Part` via
 * [partBindingCode].
 */
private fun buildComposedBuilderFunction(
    model: ModuleModel,
    generatedClassName: String,
): FunSpec {
    val moduleClassName = model.moduleClassName
    val ownMemberNames = model.ownMembers.mapTo(mutableSetOf()) { it.name }

    val builderFun = FunSpec.builder(model.simpleName).returns(moduleClassName)
    if (model.visibility == Visibility.INTERNAL) {
        builderFun.addModifiers(KModifier.INTERNAL)
    }

    for (parent in model.parents) {
        builderFun.addParameter(parent.paramName, parent.parameterClassName)
    }
    for (member in model.ownMembers) {
        val paramBuilder = ParameterSpec.builder(member.name, bindingTypeOf(moduleClassName, member))
        if (member.hasDefaultImplementation) {
            paramBuilder.defaultValue("null")
        }
        builderFun.addParameter(paramBuilder.build())
    }

    // Before reading the parents' generated code, which may be out of date.
    signatureCheckFunctionOf(model)?.let { builderFun.addStatement("%N()", it) }

    val callCode = CodeBlock.builder()
        .add("return %N(\n", generatedClassName)
        .indent()
        .apply {
            for (member in model.allMembers) {
                val valueCode = if (member.name in ownMemberNames) {
                    CodeBlock.of("%N", member.name)
                } else {
                    val parent = model.parentByMemberName.getValue(member.name)
                    if (parent.partClassName != null) {
                        partBindingCode(member, CodeBlock.of("%N", parent.paramName), parent, copied = false)
                    } else {
                        parentBindingCode(member, parent.paramName, parent)
                    }
                }
                addStatement("%N = %L,", "${member.name}Binding", valueCode)
            }
        }
        .unindent()
        .add(")\n")
        .build()

    return builderFun.addCode(callCode).build()
}

private val SUPPRESS = ClassName("kotlin", "Suppress")

/** The receiver of the extension function [functionName], labeled for use in its default values. */
private fun receiverOf(functionName: String): CodeBlock = CodeBlock.of("this@%L", functionName)

/**
 * The members of [model] in the order the parameters of its `inaraCopy<Module>` function (see
 * [buildCopyInterface]) take them: sorted by name, since a module read from a library lists its members
 * in another order than its source did - and the generated class of a module extending it must
 * override that function with the exact parameter list the library's own generated code declares.
 */
private fun copyParametersOf(model: ModuleModel): List<MemberModel> = model.allMembers.sortedBy { it.name }

/**
 * The `Inara<Module>Copy` interface of [model] (see [copyInterfaceNameOf]): one abstract
 * `inaraCopy<Module>` function taking a binding per member, typed on the module, which builds a copy of
 * the module it is called on. It extends the copy interface of every closest `@DIModule` ancestor, so
 * the `Inara<Module>` class of a module implements the copy function of each of its ancestors (see
 * [buildAncestorCopyImplementation]).
 */
private fun buildCopyInterface(model: ModuleModel, originatingFiles: List<KSFile>): TypeSpec {
    val ancestors = model.diModuleAncestors
    val closest = ancestors.filter { a ->
        ancestors.none { b -> b !== a && b.diModuleAncestors.any { it.moduleClassName == a.moduleClassName } }
    }
    val builder = TypeSpec.interfaceBuilder(copyInterfaceOf(model))
        .apply { if (model.visibility == Visibility.INTERNAL) addModifiers(KModifier.INTERNAL) }
        .addAnnotation(INTERNAL_INARA_GENERATION)
        .addKdoc("Implemented by the generated class of [%T] and of every module extending it: builds a copy of the module it is called on.\n", model.moduleClassName)
    for (ancestor in closest) builder.addSuperinterface(copyInterfaceOf(ancestor))
    for (file in originatingFiles) builder.addOriginatingKSFile(file)
    val function = FunSpec.builder(copyMemberFunctionNameOf(model))
        .addModifiers(KModifier.ABSTRACT)
        .returns(model.moduleClassName)
    for (member in copyParametersOf(model)) {
        function.addParameter(member.name, bindingTypeOf(model.moduleClassName, member))
    }
    return builder.addFunction(function.build()).build()
}

/**
 * The `Inara<Module>` class's own `inaraCopy<Module>` (see [buildCopyInterface]): a new `Inara<Module>`
 * holding, for each member, the binding given for it - or a copy of the one this module holds, when
 * given `Copy` (see `BindingImpls.copyOr`). A copy never shares state: a `single` or `multiplex` starts
 * unbuilt in the new module.
 */
private fun buildOwnCopyImplementation(model: ModuleModel, generatedClassName: String): FunSpec {
    val function = FunSpec.builder(copyMemberFunctionNameOf(model))
        .addModifiers(KModifier.OVERRIDE)
        .returns(model.moduleClassName)
    for (member in copyParametersOf(model)) {
        function.addParameter(member.name, bindingTypeOf(model.moduleClassName, member))
    }
    val call = CodeBlock.builder().add("return %N(\n", generatedClassName).indent()
    for (member in model.allMembers) {
        call.addStatement(
            "%N = %T.copyOr(%N, this.%N),",
            "${member.name}Binding", if (member.isSuspend) SUSPEND_BINDING_IMPLS else BINDING_IMPLS, member.name, "${member.name}Binding",
        )
    }
    call.unindent().add(")\n")
    return function.addCode(call.build()).build()
}

/**
 * Whether a binding given for [ancestorMember] - typed on its `@DIModule` ancestor - fits the slot of
 * [member], the same member as [model] sees it, typed on [model]. `Binding` is contravariant in its
 * module, so it does unless [model] redeclares the member: with a narrower type, through a plain
 * supertype that gives it its own arguments class, without the default body that a `null` stands for,
 * or in a way Inara does not bind at all.
 */
private fun fitsSlotOf(ancestorMember: MemberModel, member: MemberModel?): Boolean =
    member != null &&
        member.isSuspend == ancestorMember.isSuspend &&
        argsTypeNameOf(member) == argsTypeNameOf(ancestorMember) &&
        member.returnType.toTypeName() == ancestorMember.returnType.toTypeName() &&
        (member.hasDefaultImplementation || !ancestorMember.hasDefaultImplementation)

/**
 * The `Inara<Module>` class's `inaraCopy<Ancestor>`, for one of [model]'s `@DIModule` [ancestor]s: what
 * `copy<Ancestor>(...)` calls on a module of type [model]. It builds a copy of the whole module - a new
 * `Inara<Module>`, the only module [model]'s bindings can run in - through its own `inaraCopy<Module>`,
 * passing each binding given for one of the ancestor's members, and `Copy` for every other member.
 *
 * A member [model] redeclares in a way the ancestor's parameter does not fit (see [fitsSlotOf]) can only
 * be copied there: anything but `Copy` is rejected at runtime (see `BindingImpls.requireCopy`).
 */
private fun buildAncestorCopyImplementation(model: ModuleModel, ancestor: ModuleModel): FunSpec {
    val function = FunSpec.builder(copyMemberFunctionNameOf(ancestor))
        .addModifiers(KModifier.OVERRIDE)
        .returns(ancestor.moduleClassName)
    val membersByName = model.allMembers.associateBy { it.name }
    val fitting = HashSet<String>()
    for (ancestorMember in copyParametersOf(ancestor)) {
        function.addParameter(ancestorMember.name, bindingTypeOf(ancestor.moduleClassName, ancestorMember))
        if (fitsSlotOf(ancestorMember, membersByName[ancestorMember.name])) {
            fitting += ancestorMember.name
        } else {
            function.addStatement(
                "%T.requireCopy(%N, %S, %S, %S, %S)",
                BINDING_IMPLS, ancestorMember.name, ancestorMember.name,
                copyFunctionName(ancestor.simpleName), model.simpleName, copyFunctionName(model.simpleName),
            )
        }
    }
    val call = CodeBlock.builder().add("return %N(\n", copyMemberFunctionNameOf(model)).indent()
    for (member in model.allMembers) {
        if (member.name in fitting) {
            call.addStatement("%N = %N,", member.name, member.name)
        } else {
            call.addStatement("%N = %L,", member.name, copyMarkerCode(member))
        }
    }
    call.unindent().add(")\n")
    return function.addCode(call.build()).build()
}

/** `.inaraCopy<Module>(a = …, b = …)` on the copyable receiver (see [copyableReceiverCode]), one
 * argument per member of [model], given by [argument]. */
private fun copyCallCode(model: ModuleModel, argument: (MemberModel) -> CodeBlock): CodeBlock {
    val call = CodeBlock.builder()
        .add("return %L.%N(\n", copyableReceiverCode(model), copyMemberFunctionNameOf(model))
        .indent()
    for (member in model.allMembers) {
        call.addStatement("%N = %L,", member.name, argument(member))
    }
    return call.unindent().add(")\n").build()
}

/**
 * Emits every copy function for [model], all named `copy<Module>` (see [copyFunctionName]): a
 * name shared by every module's copy functions would make a call on a child module naming only
 * inherited members match a parent's copy as well as the child's own.
 *
 * Each calls the receiver's `inaraCopy<Module>` (see [buildCopyInterface]), which the generated class
 * of the module and of every module extending it implements - so the copy is a new module of the
 * receiver's own type, with its own state. A receiver that was not generated by Inara is reported (see
 * [copyableReceiverCode]): it has no bindings to copy. They are:
 * - a no-argument overload, copying every binding. Always emitted - it is also what keeps a bare
 *   `copy<Module>()` call from being ambiguous between the overloads.
 * - an overload taking one `Binding`/`SuspendBinding` per member in [ModuleModel.allMembers], each
 *   defaulting to `Copy`: "a copy of the binding the receiver holds". A default-body member's
 *   parameter is nullable, so that a caller can pass an explicit `null` to force it back to the
 *   interface's own body. Only emitted when there is at least one member - with none, it would take no
 *   parameters and collide with the no-arg overload.
 * - if [ModuleModel.isComposed], an extra overload taking one already-built module instance per
 *   `@DIModule` parent (each defaulting to the receiver itself) - lets a caller swap out a whole parent
 *   module at once instead of rebinding its members individually. See [buildModuleOverrideCopyFunction].
 */
internal fun buildCopyFunctions(model: ModuleModel): List<FunSpec> {
    val name = copyFunctionName(model.simpleName)
    val moduleClassName = model.moduleClassName

    val noArgCopy = FunSpec.builder(name)
        .receiver(moduleClassName)
        .returns(moduleClassName)
        .apply { if (model.visibility == Visibility.INTERNAL) addModifiers(KModifier.INTERNAL) }
        .addCode(copyCallCode(model, ::copyMarkerCode))
        .build()

    val copyFunctions = mutableListOf(noArgCopy)

    if (model.allMembers.isNotEmpty()) {
        val memberOverride = FunSpec.builder(name)
            .receiver(moduleClassName)
            .returns(moduleClassName)
            .apply { if (model.visibility == Visibility.INTERNAL) addModifiers(KModifier.INTERNAL) }
        for (member in model.allMembers) {
            memberOverride.addParameter(
                ParameterSpec.builder(member.name, bindingTypeOf(moduleClassName, member)).defaultValue(copyMarkerCode(member)).build()
            )
        }
        copyFunctions += memberOverride.addCode(copyCallCode(model) { CodeBlock.of("%N", it.name) }).build()
    }

    if (model.isComposed) {
        copyFunctions += buildModuleOverrideCopyFunction(model, name)
    }

    return copyFunctions
}

/**
 * Emits every shadow function for [model], all named `shadow<Module>` (see [shadowFunctionName]),
 * for the same reason as [buildCopyFunctions]. They are:
 * - a no-argument overload that returns the receiver unchanged. Always emitted.
 * - an overload taking one `Binding`/`SuspendBinding` per member in [ModuleModel.allMembers],
 *   building the `Inara<Module>` class. Only emitted when there is at least one member. See
 *   [buildMemberShadowFunction].
 *
 * Unlike a copy, an omitted parameter never carries the receiver's stored binding across: it
 * delegates to the receiver itself, so the receiver keeps evaluating against its own members and
 * never sees what the shadowing module overrides.
 */
internal fun buildShadowFunctions(model: ModuleModel): List<FunSpec> {
    val name = shadowFunctionName(model.simpleName)
    val moduleClassName = model.moduleClassName
    val generatedClassName = inaraName(model.generatedBaseName)

    val noArgShadow = FunSpec.builder(name)
        .receiver(moduleClassName)
        .returns(moduleClassName)
        .apply { if (model.visibility == Visibility.INTERNAL) addModifiers(KModifier.INTERNAL) }
        .addStatement("return this")
        .build()

    val shadowFunctions = mutableListOf(noArgShadow)

    if (model.allMembers.isNotEmpty()) {
        shadowFunctions += buildMemberShadowFunction(moduleClassName, generatedClassName, model.allMembers, model.visibility, name)
    }

    return shadowFunctions
}

/**
 * The shadow overload that lets any individual member's binding be overridden, named [name].
 *
 * Every parameter defaults to a current-value delegate over the receiver (see
 * [delegateBindingCode]) - always, even when the receiver is the generated implementation, since
 * carrying its stored binding across would re-bind that binding's receiver to the new module. An
 * omitted member is therefore evaluated by the receiver, against the receiver, and a memoized
 * binding is built and kept by the receiver alone. A default-body member keeps its nullable
 * parameter: an explicit `null` runs the interface's own body against the *new* module.
 */
private fun buildMemberShadowFunction(
    moduleClassName: ClassName,
    generatedClassName: String,
    members: List<MemberModel>,
    visibility: Visibility,
    name: String,
): FunSpec {
    val funBuilder = FunSpec.builder(name)
        .receiver(moduleClassName)
        .returns(moduleClassName)
    if (visibility == Visibility.INTERNAL) {
        funBuilder.addModifiers(KModifier.INTERNAL)
    }

    for (member in members) {
        val paramBuilder = ParameterSpec.builder(member.name, bindingTypeOf(moduleClassName, member))
        paramBuilder.defaultValue(delegateBindingCode(member, receiverOf(name)))
        funBuilder.addParameter(paramBuilder.build())
    }

    val callCode = CodeBlock.builder()
        .add("return %N(\n", generatedClassName)
        .indent()
        .apply {
            for (member in members) {
                addStatement("%N = %N,", "${member.name}Binding", member.name)
            }
        }
        .unindent()
        .add(")\n")
        .build()

    return funBuilder.addCode(callCode).build()
}

/**
 * `kotlin.collections.setOfNotNull(<a>, <b>(), ...)` over [members], each read off [receiver] (a
 * function called without arguments, its parameters all `vararg` or defaulted), so that a nullable
 * member's `null` is left out - or an empty set when there is no member.
 *
 * `setOfNotNull` is called fully qualified: a set annotation named `NotNull` generates a
 * `setOfNotNull()` extension of its own in the same package, which must not capture the call.
 */
private fun setOfMembersCode(members: List<MemberModel>, receiver: String, elementType: TypeName): CodeBlock {
    if (members.isEmpty()) return CodeBlock.of("kotlin.collections.emptySet<%T>()", elementType)
    val body = CodeBlock.builder().add("kotlin.collections.setOfNotNull(\n").indent()
    for (member in members) {
        if (member.isFunction) body.add("%L.%N(),\n", receiver, member.name) else body.add("%L.%N,\n", receiver, member.name)
    }
    return body.unindent().add(")").build()
}

/**
 * The `InaraSets` lookup [name] (`inaraSetOf`, or `inaraSuspendSetOf` for `suspend` sets) of an
 * `Inara<Module>` class: for each of [sets] - keyed by the set annotation's qualified name - the
 * members of *this* module carrying it. This is what makes a `setOf<Annotation>()` function, declared
 * on an ancestor, answer with the members of the module it is actually called on.
 */
private fun buildSetLookupFunction(name: String, sets: List<SetModel>): FunSpec {
    val body = CodeBlock.builder().add("return when (set) {\n").indent()
    for (set in sets) {
        body.add("%S -> %L\n", set.qualifiedName, setOfMembersCode(set.members, "this", ANY.copy(nullable = true)))
    }
    body.add("else -> null\n").unindent().add("}\n")
    return FunSpec.builder(name)
        .addModifiers(KModifier.OVERRIDE)
        .apply { if (sets.first().isSuspend) addModifiers(KModifier.SUSPEND) }
        .addParameter("set", STRING)
        .returns(SET.parameterizedBy(STAR).copy(nullable = true))
        .addCode(body.build())
        .build()
}

/**
 * Emits one `fun <Module>.setOf<Annotation>(): Set<Of>` extension per set the module lists itself
 * (see [SetModel.isListed]), as visible as the module and `suspend` when the set is: it asks its
 * receiver for the set through `InaraSets`, so that it answers with the members of the module it is
 * actually called on - which may extend this one. A receiver that isn't a generated class (a
 * hand-written implementation) only gets this module's own members.
 */
internal fun buildSetFunctions(model: ModuleModel): List<FunSpec> = model.sets.filter { it.isListed }.map { set ->
    val setType = SET.parameterizedBy(set.elementTypeName)
    val funBuilder = FunSpec.builder(set.functionName)
        .receiver(model.moduleClassName)
        .returns(setType)
        .addAnnotation(AnnotationSpec.builder(SUPPRESS).addMember("%S", "UNCHECKED_CAST").build())
    if (model.visibility == Visibility.INTERNAL) {
        funBuilder.addModifiers(KModifier.INTERNAL)
    }
    if (set.isSuspend) {
        funBuilder.addModifiers(KModifier.SUSPEND)
    }
    for (file in set.originatingFiles) {
        funBuilder.addOriginatingKSFile(file)
    }

    val lookup = if (set.isSuspend) "inaraSuspendSetOf" else "inaraSetOf"
    funBuilder.addCode(
        "return (this as? %T)?.%N(%S) as %T\n    ?: %L\n",
        INARA_SETS, lookup, set.qualifiedName, setType.copy(nullable = true),
        setOfMembersCode(set.members, "this", set.elementTypeName),
    )
    funBuilder.build()
}

/**
 * The copy overload that lets a whole `@DIModule` parent be swapped out at once, named [name]: one
 * parameter per parent, each defaulting to the receiver itself (to `null` for a partial parent's
 * `Part`), calling the receiver's `inaraCopy<Module>` like every other copy function.
 *
 * An inherited member of a swapped parent gets a copy of the binding read off the new parent instance
 * (see [parentBindingCode]) or `Part` (see [partBindingCode]); every other member gets `Copy`.
 */
private fun buildModuleOverrideCopyFunction(model: ModuleModel, name: String): FunSpec {
    val funBuilder = FunSpec.builder(name)
        .receiver(model.moduleClassName)
        .returns(model.moduleClassName)
    if (model.visibility == Visibility.INTERNAL) {
        funBuilder.addModifiers(KModifier.INTERNAL)
    }

    for (parent in model.parents) {
        // A Part can't default to the receiver, which is not one: `null` keeps that parent as it is.
        val param = if (parent.partClassName != null) {
            ParameterSpec.builder(parent.paramName, parent.partClassName.copy(nullable = true)).defaultValue("null")
        } else {
            ParameterSpec.builder(parent.paramName, parent.moduleClassName).defaultValue("this")
        }
        funBuilder.addParameter(param.build())
    }
    // Before reading the parents' generated code, which may be out of date.
    signatureCheckFunctionOf(model)?.let { funBuilder.addStatement("%N()", it) }

    val receiver = receiverOf(name)
    val callCode = copyCallCode(model) { member ->
        val parent = model.parentByMemberName[member.name]
        when {
            parent == null -> copyMarkerCode(member)
            parent.partClassName != null -> CodeBlock.of(
                "if (%N != null) %L else %L",
                parent.paramName, partBindingCode(member, CodeBlock.of("%N", parent.paramName), parent, copied = true), copyMarkerCode(member),
            )
            else -> CodeBlock.of(
                "if (%N !== %L) %L else %L",
                parent.paramName, receiver, parentBindingCode(member, parent.paramName, parent, copied = true), copyMarkerCode(member),
            )
        }
    }

    return funBuilder.addCode(callCode).build()
}

/**
 * The binding for [member] read out of the `<Parent>Part` [partExpr] of the partial parent
 * [partParent], for a module composing it.
 *
 * A binding the `Part` holds itself is always copied (see [copiedBindingCode]): its body may read a
 * member the `Part` requires, which only the composing module supplies, so two modules composing the
 * same `Part` must never share its state. A member the `Part` took from one of its own parents - only
 * possible when it was built by its from-parents constructor (see [ModuleModel.hasPartFromParents]) -
 * is read off that parent exactly as a direct parent's would be: shared with a parent module instance
 * (copied when [copied]), see [parentBindingCode], or read out of a nested `Part` recursively.
 * [depth] keeps the lambda parameter names of nested reads apart.
 */
private fun partBindingCode(
    member: MemberModel,
    partExpr: CodeBlock,
    partParent: ParentModel,
    copied: Boolean,
    depth: Int = 0,
): CodeBlock {
    val partModel = checkNotNull(partParent.model) { "No model for the partial parent '${partParent.paramName}'" }
    val field = CodeBlock.of("%L.%N", partExpr, "${member.name}Binding")
    val source = partModel.parentByMemberName[member.name]
    if (source == null || !partModel.hasPartFromParents) return copiedBindingCode(member, field)

    val local = "parent$depth"
    val fromSource = if (source.partClassName != null) {
        partBindingCode(member, CodeBlock.of("%N", local), source, copied, depth + 1)
    } else {
        parentBindingCode(member, local, source, copied)
    }
    // Built by the flattened constructor: the Part holds the binding itself, nullable only because
    // the from-parents constructor leaves it unset.
    val flattened = copiedBindingCode(member, if (member.hasDefaultImplementation) field else CodeBlock.of("%L!!", field))
    return CodeBlock.of(
        "%L.%N.let { %N -> if (%N != null) %L else %L }",
        partExpr, source.paramName, local, local, fromSource, flattened,
    )
}

/**
 * The `<Module>Part` class of a partial module (see [ModuleModel.isPartial]): what a
 * `@DIModule(composed = true)` module takes in place of a built instance of it. It holds one binding
 * per [ModuleModel.partMembers] entry - every member but those of its `@DIModule.Required` parents -
 * typed on the module itself, so a body may read a required member through its receiver. It does
 * not implement the module: nothing could answer for the required members.
 *
 * Its constructors are its builders. It has no primary constructor, so that both secondary ones can
 * fill its properties their own way:
 * - the flattened one takes a binding per part member, named after it (`null` by default for a
 *   default-body member);
 * - with [ModuleModel.hasPartFromParents], a second one takes one already-built parent per provided
 *   `@DIModule` parent - its `Part` for a partial one - plus a binding per own / plain-supertype
 *   member. The parents are stored as they are and the bindings they provide are left `null`: a
 *   composing module reads them off the parent itself (see [partBindingCode]), sharing them.
 *
 * Its properties are `public`, for a composing module generated in another compilation, but behind
 * `@InternalInaraGeneration`.
 */
private fun buildPartType(model: ModuleModel, originatingFiles: List<KSFile>): TypeSpec {
    val partClassName = checkNotNull(model.partClassName)
    val moduleClassName = model.moduleClassName
    val fromParents = model.hasPartFromParents
    val providedParents = model.parents.filter { !it.isRequired }
    fun isParentSourced(member: MemberModel): Boolean = model.parentByMemberName[member.name] != null
    fun fieldType(member: MemberModel): TypeName =
        bindingTypeOf(moduleClassName, member, nullable = member.hasDefaultImplementation || (fromParents && isParentSourced(member)))
    val optIn = AnnotationSpec.builder(INTERNAL_INARA_GENERATION).build()

    val classBuilder = TypeSpec.classBuilder(partClassName)
        .apply { if (model.visibility == Visibility.INTERNAL) addModifiers(KModifier.INTERNAL) }
        .addKdoc(
            "The bindings of every member [%T] provides, to compose it into a module that provides what it requires.\n",
            moduleClassName,
        )
    for (file in originatingFiles) {
        classBuilder.addOriginatingKSFile(file)
    }
    signatureCheckFunctionOf(model)?.let { classBuilder.addInitializerBlock(CodeBlock.of("%N()\n", it)) }

    if (fromParents) {
        for (parent in providedParents) {
            classBuilder.addProperty(
                PropertySpec.builder(parent.paramName, parent.parameterClassName.copy(nullable = true)).addAnnotation(optIn).build()
            )
        }
    }
    for (member in model.partMembers) {
        classBuilder.addProperty(PropertySpec.builder("${member.name}Binding", fieldType(member)).addAnnotation(optIn).build())
    }

    val flattened = FunSpec.constructorBuilder()
    for (member in model.partMembers) {
        val param = ParameterSpec.builder(member.name, bindingTypeOf(moduleClassName, member))
        if (member.hasDefaultImplementation) param.defaultValue("null")
        flattened.addParameter(param.build())
    }
    if (fromParents) {
        for (parent in providedParents) flattened.addStatement("this.%N = null", parent.paramName)
    }
    for (member in model.partMembers) {
        flattened.addStatement("this.%N = %N", "${member.name}Binding", member.name)
    }
    classBuilder.addFunction(flattened.build())

    if (fromParents) {
        val byParents = FunSpec.constructorBuilder()
        for (parent in providedParents) {
            byParents.addParameter(parent.paramName, parent.parameterClassName)
        }
        for (member in model.partMembers.filterNot(::isParentSourced)) {
            val param = ParameterSpec.builder(member.name, bindingTypeOf(moduleClassName, member))
            if (member.hasDefaultImplementation) param.defaultValue("null")
            byParents.addParameter(param.build())
        }
        for (parent in providedParents) byParents.addStatement("this.%N = %N", parent.paramName, parent.paramName)
        for (member in model.partMembers) {
            if (isParentSourced(member)) {
                byParents.addStatement("this.%N = null", "${member.name}Binding")
            } else {
                byParents.addStatement("this.%N = %N", "${member.name}Binding", member.name)
            }
        }
        classBuilder.addFunction(byParents.build())
    }

    classBuilder.addFunction(buildPartToStringFunction(model))
    return classBuilder.build()
}

/**
 * The debug `toString()` of a `<Module>Part` class, in the style of [buildToStringFunction]: a
 * `part <Module> (requires <Required>, ...)` header, then one line per part member - `[default]` for a
 * default-body member left unbound, `[from <parent>]` for one read off a parent the `Part` was built
 * from.
 */
private fun buildPartToStringFunction(model: ModuleModel): FunSpec {
    val required = model.parents.filter { it.isRequired }.joinToString(", ") { it.declaration.simpleName.asString() }
    val header = "part ${model.simpleName} (requires $required) {"
    val expression = if (model.partMembers.isEmpty()) {
        CodeBlock.of("%S", "$header}")
    } else {
        val body = CodeBlock.builder().add("%S", "$header\n")
        for (member in model.partMembers) {
            val bindingPropertyName = "${member.name}Binding"
            val source = model.parentByMemberName[member.name]
            val bindingText = when {
                source != null && model.hasPartFromParents -> CodeBlock.of(
                    "(if (%N != null) %S else (%N ?: %S))",
                    source.paramName, "[from ${source.paramName}]", bindingPropertyName, "[default]",
                )
                member.hasDefaultImplementation -> CodeBlock.of("(%N ?: %S)", bindingPropertyName, "[default]")
                else -> CodeBlock.of("%N", bindingPropertyName)
            }
            body.add(" +\n    %S + %L + %S", "    ${memberSignature(member)} => ", bindingText, "\n")
        }
        body.add(" +\n    %S", "}")
        body.build()
    }
    return FunSpec.builder("toString")
        .addModifiers(KModifier.OVERRIDE)
        .returns(STRING)
        .addStatement("return %L", expression)
        .build()
}

/**
 * `@InaraGenerated(format = …, dependencies = […])` on the `Inara<Module>` class: the version of the
 * generated code, and the signature of each library ancestor (see [ModuleModel.dependencies]) as seen
 * now - what the processor of a module reading this one compares with the ancestors it sees then.
 */
private fun inaraGeneratedAnnotation(model: ModuleModel): AnnotationSpec {
    val dependencies = model.dependencies.map { CodeBlock.of("%S", "${it.qualifiedName}\n${it.signature}") }
    return AnnotationSpec.builder(INARA_GENERATED)
        .addMember("format = %L", GENERATION_FORMAT)
        .apply { if (dependencies.isNotEmpty()) addMember("dependencies = [%L]", dependencies.joinToCode(", ")) }
        .build()
}

/**
 * `inaraSignatureOf<Module>`: the hash of the module's [ModuleModel.signature], as it is when the
 * module is compiled. A getter rather than a `const`, which the compiler would copy into the code of
 * the modules reading it: they must read the value of the module they run with.
 */
private fun buildSignatureProperty(model: ModuleModel): PropertySpec {
    val property = signaturePropertyOf(model.moduleClassName.packageName, model.generatedBaseName)
    return PropertySpec.builder(property.simpleName, STRING)
        .apply { if (model.visibility == Visibility.INTERNAL) addModifiers(KModifier.INTERNAL) }
        .addAnnotation(INTERNAL_INARA_GENERATION)
        .getter(FunSpec.getterBuilder().addStatement("return %S", signatureHash(model.signature)).build())
        .build()
}

/** The private function checking the signatures of [model]'s library ancestors - `null` when it has
 * none (see [buildSignatureCheck]). */
private fun signatureCheckFunctionOf(model: ModuleModel): String? =
    if (model.dependencies.isEmpty()) null else "inaraCheckSignaturesOf${model.generatedBaseName}"

/**
 * For a module with library ancestors (see [ModuleModel.dependencies]): a private function checking,
 * once, that each of them exposes the signature hash it had when this module was compiled (see
 * `InaraSignatures.check`), and the private flag it is checked once with. It runs when the
 * `Inara<Module>` class or the `<Module>Part` class is built, and before the composed builder or the
 * parent-swapping copy read the generated code of the parents.
 */
private fun buildSignatureCheck(model: ModuleModel): Pair<PropertySpec, FunSpec>? {
    val name = signatureCheckFunctionOf(model) ?: return null
    val flag = PropertySpec.builder("inaraSignaturesCheckedOf${model.generatedBaseName}", BOOLEAN, KModifier.PRIVATE)
        .mutable()
        .initializer("false")
        .build()
    val function = FunSpec.builder(name)
        .addModifiers(KModifier.PRIVATE)
        .addStatement("if (%N) return", flag)
        .apply {
            for (dependency in model.dependencies) {
                addStatement(
                    "%T.check(%S, %S, %S, %M)",
                    INARA_SIGNATURES, model.moduleClassName.canonicalName, dependency.qualifiedName,
                    signatureHash(dependency.signature), dependency.signatureProperty,
                )
            }
        }
        .addStatement("%N = true", flag)
        .build()
    return flag to function
}
