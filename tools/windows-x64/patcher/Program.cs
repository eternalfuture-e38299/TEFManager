using Mono.Cecil;
using Mono.Cecil.Cil;
using static Mono.Cecil.Cil.OpCodes;

Console.OutputEncoding = System.Text.Encoding.UTF8;

try
{
    if (args.Length != 1)
        throw new ArgumentException("Usage: PatchTerraria <staging-directory>");

    new TerrariaPatcher(Path.GetFullPath(args[0])).Patch();
    return 0;
}
catch (Exception error)
{
    Console.Error.WriteLine(error.Message);
    return 1;
}

internal sealed class TerrariaPatcher(string root)
{
    private const string Xna = "Microsoft.Xna.Framework";
    private const string IsWindows = "System.Boolean ReLogic.OS.Platform::get_IsWindows()";

    public void Patch()
    {
        using var resolver = new DefaultAssemblyResolver();
        resolver.AddSearchDirectory(root);
        resolver.AddSearchDirectory(Path.GetDirectoryName(typeof(object).Assembly.Location)!);
        var reader = new ReaderParameters { AssemblyResolver = resolver };
        using var game = ModuleDefinition.ReadModule(PathInCopy("Terraria.original.exe"), reader);
        var version = ValidateGame(game);
        using var adapter = ModuleDefinition.ReadModule(PathInCopy("SdlWindowCompat.dll"));
        PatchFna(adapter);
        using var fna = ModuleDefinition.ReadModule(PathInCopy("FNA.dll"));

        ExtractDependencies(game, reader);
        foreach (var name in new[] { "ReLogic.dll", "Steamworks.NET.dll", "RailSDK.Net.dll" })
        {
            var path = PathInCopy(name);
            using (var module = ModuleDefinition.ReadModule(path, reader))
            {
                SetCompatibilityReferences(module, fna.Assembly.Name);
                if (name == "ReLogic.dll")
                    PatchReLogic(module, fna, adapter);

                module.Write(path + ".new");
            }
            File.Move(path + ".new", path, overwrite: true);
        }

        PatchGame(game);
        PatchOpenFolder(game);
        SetCompatibilityReferences(game, fna.Assembly.Name);
        StripReadOnlyCounts(game, "Terraria.ID.NPCID");
        StripReadOnlyCounts(game, "Terraria.ID.NPCHeadID");
        game.Write(PathInCopy("Terraria.x64.dll"));
        File.WriteAllText(PathInCopy("terraria-version.txt"), version.ToString());
    }

    /* TEFKernel 在运行时抬高这两个 Count（自定义内容总数）。
     * CoreCLR 的 RyuJIT 会对「readonly + 常量初始化」的静态字段做
     * 常量折叠：运行时改值对已优化代码无效。摘掉 InitOnly 让它们
     * 按普通 static 处理（JIT 不折叠普通字段），运行时抬高全局生效，
     * 行为与 Linux/Mono 桌面一致——内核因此可以删除 _WIN64 双轨方案
     * （FieldReadHook / bounds[] 手工清单），保留为休眠兜底。 */
    private static void StripReadOnlyCounts(ModuleDefinition module, string typeName)
    {
        var type = module.GetType(typeName)
            ?? throw new InvalidDataException($"Terraria changed the ID classes: {typeName}.");
        var field = type.Fields.SingleOrDefault(f => f.Name == "Count" && f.IsStatic)
            ?? throw new InvalidDataException($"{typeName} changed its Count field.");
        field.Attributes &= ~FieldAttributes.InitOnly;
    }

    private static Version ValidateGame(ModuleDefinition game)
    {
        var name = game.Assembly.Name;
        if (name.Name != "Terraria" || game.Architecture != TargetArchitecture.I386 ||
            !game.Attributes.HasFlag(ModuleAttributes.Required32Bit) ||
            game.EntryPoint?.FullName != "System.Void Terraria.WindowsLaunch::Main(System.String[])")
            throw new InvalidDataException("Select the original 32-bit Terraria Windows client.");

        var version = name.Version;
        if (version.Major != 1 || version.Minor != 4 || version.Build != 6 || version.Revision < 2)
            throw new InvalidDataException($"Terraria {version} is outside the supported 1.4.6.2+ hotfix series.");

        var steam = game.AssemblyReferences.SingleOrDefault(reference => reference.Name == "Steamworks.NET");
        if (steam?.Version != new Version(2024, 8, 0, 0))
            throw new InvalidDataException($"Terraria {version} changed the Steamworks binding.");

        return version;
    }

    private void PatchFna(ModuleDefinition adapter)
    {
        var path = PathInCopy("FNA.dll");
        using (var fna = ModuleDefinition.ReadModule(path))
        {
            var opener = RequireType(fna, "FAudio").Methods.SingleOrDefault(method =>
                method.Name == "FAudio_fopen" && method.HasBody && method.Parameters.Count == 1 &&
                method.Parameters[0].ParameterType.FullName == "System.String")
                ?? throw new InvalidDataException("Unexpected FNA streaming wave-bank entry point.");

            var adjustPath = RequireMethod(RequireType(adapter, "SdlWindowCompat"), "GetWaveBankPath");
            var il = opener.Body.GetILProcessor();
            var entry = opener.Body.Instructions[0];
            il.InsertBefore(entry, Instruction.Create(Ldarg_0));
            il.InsertBefore(entry, Instruction.Create(Call, fna.ImportReference(adjustPath)));
            il.InsertBefore(entry, Instruction.Create(Starg, opener.Parameters[0]));
            fna.Write(path + ".new");
        }
        File.Move(path + ".new", path, overwrite: true);
    }

    private void ExtractDependencies(ModuleDefinition game, ReaderParameters reader)
    {
        foreach (var resource in game.Resources.OfType<EmbeddedResource>().Where(resource =>
                     resource.Name.EndsWith(".dll", StringComparison.OrdinalIgnoreCase)))
        {
            var bytes = resource.GetResourceData();
            using var stream = new MemoryStream(bytes);
            using var module = ModuleDefinition.ReadModule(stream, reader);
            string name = module.Name;
            if (Path.GetFileName(name) != name || !name.EndsWith(".dll", StringComparison.OrdinalIgnoreCase))
                throw new InvalidDataException($"Invalid embedded assembly name: {name}");

            using var output = new FileStream(PathInCopy(name), FileMode.CreateNew, FileAccess.Write);
            output.Write(bytes);
        }
    }

    private static void SetCompatibilityReferences(ModuleDefinition module, AssemblyNameDefinition fna)
    {
        module.Attributes &= ~(ModuleAttributes.Required32Bit | ModuleAttributes.Preferred32Bit);
        foreach (var reference in module.AssemblyReferences.Where(reference =>
                     reference.Name.StartsWith(Xna, StringComparison.Ordinal) &&
                     reference.Name != Xna + ".Content.Pipeline"))
        {
            reference.Name = fna.Name;
            reference.Version = fna.Version;
            reference.PublicKeyToken = fna.PublicKeyToken;
            reference.HasPublicKey = false;
        }

        foreach (var native in module.ModuleReferences.Where(native => native.Name == "steam_api"))
            native.Name = "steam_api64";
    }

    private static void PatchReLogic(ModuleDefinition module, ModuleDefinition fna, ModuleDefinition adapter)
    {
        var textInput = RequireType(fna, Xna + ".Input.TextInputEXT");
        var ime = RequireType(module, "ReLogic.Localization.IME.FnaIme");
        var callback = RequireMethod(ime, "OnCharCallback");
        var actionConstructor = typeof(Action<char>).GetConstructor([typeof(object), typeof(IntPtr)])!;

        foreach (var (name, eventMethod, toggle) in new[]
                 {
                     ("OnEnable", "add_TextInput", "StartTextInput"),
                     ("OnDisable", "remove_TextInput", "StopTextInput")
                 })
        {
            var il = ReplaceBody(RequireMethod(ime, name));
            il.Emit(Ldarg_0);
            il.Emit(Ldftn, callback);
            il.Emit(Newobj, module.ImportReference(actionConstructor));
            il.Emit(Call, module.ImportReference(RequireMethod(textInput, eventMethod)));
            il.Emit(Call, module.ImportReference(RequireMethod(textInput, toggle)));
            il.Emit(Ret);
        }

        var source = RequireMethod(RequireType(module, "ReLogic.OS.Linux.LinuxPlatform"), "InitializeClientServices");
        var instructions = source.Body.Instructions;
        if (instructions.Count != 4 || instructions[0].OpCode != Ldarg_0 ||
            instructions[1].OpCode != Newobj || instructions[1].Operand is not MethodReference ctor ||
            ctor.DeclaringType != ime || instructions[2].OpCode != Call ||
            instructions[2].Operand is not MethodReference register || register.Name != "RegisterService" ||
            instructions[3].OpCode != Ret)
            throw new InvalidDataException("ReLogic changed the FNA input service initializer.");

        var io = ReplaceBody(RequireMethod(RequireType(module, "ReLogic.OS.Windows.WindowsPlatform"),
            "InitializeClientServices"));
        io.Emit(Ldarg_0);
        io.Emit(Newobj, ctor);
        io.Emit(Call, register);
        io.Emit(Ret);

        var window = RequireType(module, "ReLogic.OS.Windows.WindowService");
        foreach (var replacement in RequireType(adapter, "SdlWindowCompat").Methods.Where(method =>
                     method.IsPublic && method.IsStatic && method.Name != "GetWaveBankPath"))
        {
            var method = RequireMethod(window, replacement.Name);
            if (replacement.ReturnType.FullName != method.ReturnType.FullName ||
                !replacement.Parameters.Select(parameter => parameter.ParameterType.FullName).SequenceEqual(
                    method.Parameters.Select(parameter => parameter.ParameterType.FullName)))
                throw new InvalidDataException($"ReLogic changed the window API: {method.Name}.");

            var il = ReplaceBody(method);
            foreach (var parameter in method.Parameters)
                il.Emit(Ldarg, parameter);
            il.Emit(Call, module.ImportReference(replacement));
            il.Emit(Ret);
        }
    }

    private static void PatchOpenFolder(ModuleDefinition game)
    {
        var method = RequireMethod(RequireType(game, "Terraria.Utils"), "OpenFolder");
        var il = method.Body.GetILProcessor();
        var instructions = method.Body.Instructions;
        var start = instructions.SingleOrDefault(i => i.Operand is MethodReference m &&
            m.FullName == "System.Diagnostics.Process System.Diagnostics.Process::Start(System.String)");
        var startInfo = (MethodReference)instructions.First(i => i.Operand is MethodReference m &&
            m.FullName == "System.Diagnostics.Process System.Diagnostics.Process::Start(System.Diagnostics.ProcessStartInfo)").Operand;
        if (start == null && instructions.Count(i => i.Operand is MethodReference m && m.FullName == startInfo.FullName) == 2)
            return;
        if (start == null)
            throw new InvalidDataException("Unexpected Terraria.Utils.OpenFolder implementation.");
        var ctor = (MethodReference)instructions.Single(i => i.OpCode == Newobj &&
            i.Operand is MethodReference m && m.DeclaringType.FullName == "System.Diagnostics.ProcessStartInfo").Operand;
        var shell = (MethodReference)instructions.Single(i => i.Operand is MethodReference m &&
            m.Name == "set_UseShellExecute").Operand;
        il.InsertBefore(start, Instruction.Create(Newobj, ctor));
        il.InsertBefore(start, Instruction.Create(Dup));
        il.InsertBefore(start, Instruction.Create(Ldc_I4_1));
        il.InsertBefore(start, Instruction.Create(Callvirt, shell));
        start.Operand = startInfo;
    }

    private static void PatchGame(ModuleDefinition game)
    {
        var main = RequireType(game, "Terraria.Main");
        var constructor = RequireMethod(main, ".ctor");
        var baseCall = constructor.Body.Instructions.SingleOrDefault(instruction =>
            instruction.OpCode == Call &&
            instruction.Operand is MethodReference method &&
            method.FullName == $"System.Void {Xna}.Game::.ctor()")
            ?? throw new InvalidDataException("Terraria changed the XNA game constructor.");
        constructor.Body.GetILProcessor().InsertBefore(baseCall, Instruction.Create(Ldc_I4_0));
        ((MethodReference)baseCall.Operand).Parameters.Add(new ParameterDefinition(game.TypeSystem.Boolean));

        foreach (var (name, count) in new[] { ("LoadSettings", 1), ("SetDisplayMode", 5) })
        {
            var method = RequireMethod(main, name);
            var checks = method.Body.Instructions.Where(instruction =>
                IsWindowsCall(instruction) &&
                !IsCorePinning(instruction.Previous) && !IsCorePinning(instruction.Previous?.Previous)).ToArray();
            if (checks.Length != count)
                throw new InvalidDataException($"Terraria changed the window checks in {name}.");
            foreach (var check in checks)
                DisableWindowsBranch(check);
        }

        foreach (var name in new[] {
                     "IsBorderlessDisplayAvailable", "SetBorderlessFormStyle", "ApplyBorderlessResolution",
                     "SetDisplayModeAsBorderless" })
            ReturnDefault(RequireMethod(main, name));

        var window = RequireType(game, "Terraria.Graphics.WindowStateController");
        foreach (var name in new[] { "TryMovingToScreen", "get_CanMoveWindowAcrossScreens", "get_ScreenDeviceName" })
            ReturnDefault(RequireMethod(window, name));

        var focusChecks = RequireMethod(RequireType(game, "Terraria.FocusHelper"), "UpdateFocus")
            .Body.Instructions.Where(IsWindowsCall).ToArray();
        if (focusChecks.Length != 2)
            throw new InvalidDataException("Terraria changed the focus checks.");
        DisableWindowsBranch(focusChecks[0]);

        var shaderReader = RequireType(game, "Terraria.Testing.FxReader");
        foreach (var nested in shaderReader.NestedTypes.Where(type =>
                     type.BaseType?.Scope.Name == Xna + ".Content.Pipeline").ToArray())
            shaderReader.NestedTypes.Remove(nested);

        var shaderCompiler = ReplaceBody(RequireMethod(shaderReader, "FromStream"));
        shaderCompiler.Emit(Ldstr, "Runtime shader compilation is unavailable in the x64 prototype.");
        shaderCompiler.Emit(Newobj, game.ImportReference(typeof(NotSupportedException).GetConstructor([typeof(string)])!));
        shaderCompiler.Emit(Throw);
    }

    private static bool IsWindowsCall(Instruction instruction) =>
        instruction.Operand is MethodReference method && method.FullName == IsWindows;

    private static bool IsCorePinning(Instruction? instruction) =>
        instruction?.Operand is FieldReference field && field.Name == "UnpinFromCore0";

    private static void DisableWindowsBranch(Instruction check)
    {
        check.OpCode = Ldc_I4_0;
        check.Operand = null;
    }

    private static void ReturnDefault(MethodDefinition method)
    {
        var il = ReplaceBody(method);
        switch (method.ReturnType.MetadataType)
        {
            case MetadataType.Boolean: il.Emit(Ldc_I4_0); break;
            case MetadataType.String: il.Emit(Ldstr, string.Empty); break;
            case MetadataType.Void: break;
            default: throw new InvalidDataException($"Unexpected return type in {method.FullName}.");
        }
        il.Emit(Ret);
    }

    private static ILProcessor ReplaceBody(MethodDefinition method)
    {
        method.Body = new MethodBody(method);
        return method.Body.GetILProcessor();
    }

    private static TypeDefinition RequireType(ModuleDefinition module, string name) =>
        module.GetType(name) ?? throw new InvalidDataException($"Missing {name} in {module.Name}.");

    private static MethodDefinition RequireMethod(TypeDefinition type, string name) =>
        type.Methods.SingleOrDefault(method => method.Name == name && method.HasBody)
        ?? throw new InvalidDataException($"Missing {type.FullName}::{name}.");

    private string PathInCopy(string name) => Path.Combine(root, name);
}
