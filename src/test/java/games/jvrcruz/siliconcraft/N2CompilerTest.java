package games.jvrcruz.siliconcraft;

import games.jvrcruz.siliconcraft.vm.InstructionSet;
import games.jvrcruz.siliconcraft.vm.VirtualCpu;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class N2CompilerTest {

    private VirtualCpu runCpu(byte[] bytecode, int maxSteps) {
        VirtualCpu cpu = new VirtualCpu();
        cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 65536, bytecode, false, 0);
        cpu.powerOn();
        for (int i = 0; i < maxSteps && cpu.getState() == VirtualCpu.State.RUNNING; i++) {
            cpu.step();
        }
        return cpu;
    }

    @Test
    void collectsTemporaryObjectsInASmallHeap() {
        var compiled = TestScc.compileN2("""
                import <std>

                class Node {
                    func init(value)
                        this.value = value
                        this.next = 0
                    end
                }

                func discard_cycle()
                    local a = Node(11)
                    local b = Node(22)
                    a.next = b
                    b.next = a
                end

                func main()
                    local keep = [Node(97)]
                    local iteration = 0
                    while iteration < 1000 do
                        discard_cycle()
                        iteration = iteration + 1
                    end
                    print(keep[0].value)
                    print("Finished")
                end
                """);
        assertTrue(compiled.success(), compiled.errors().toString());
        assertTrue(compiled.requiredInstructions().contains("GALLOC"));

        var cpu = new VirtualCpu();
        cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 16512, compiled.bytecode(), false, 0);
        cpu.powerOn();
        for (int cycle = 0; cycle < 250 && cpu.getState() == VirtualCpu.State.RUNNING; cycle++) {
            cpu.tick(1000);
        }

        assertEquals(VirtualCpu.State.HALTED, cpu.getState());
        assertTrue(cpu.getTerminalOutput().contains("97"), cpu.getTerminalOutput().toString());
        assertTrue(cpu.getTerminalOutput().contains("Finished"), cpu.getTerminalOutput().toString());
    }

    @Test
    public void testClassDefinitionAndInstantiation() {
        String code = """
                import <lib/io>

                class Player {
                    func init()
                        print("Player initiated")
                    end
                }

                func main()
                    local p = Player()
                end
                """;

        TestScc.CompileResult result = TestScc.compileN2(code);
        assertTrue(result.success(), "N2 compilation should succeed: " + result.errors());
        assertFalse(result.assembly().isEmpty());

        VirtualCpu cpu = runCpu(result.bytecode(), 500);

        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), "CPU Error: " + cpu.getErrorMessage());
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("Player initiated")),
                "Terminal should contain 'Player initiated': " + cpu.getTerminalOutput());
    }

    @Test
    public void testClassMethodsAndFields() {
        String code = """
                import <lib/io>

                class Counter {
                    func init(start)
                        this.count = start
                    end

                    func increment()
                        this.count = this.count + 1
                    end

                    func get()
                        return this.count
                    end
                }

                func main()
                    local c = Counter(10)
                    c.increment()
                    c.increment()
                    print(c.get())
                end
                """;

        TestScc.CompileResult result = TestScc.compileN2(code);
        assertTrue(result.success(), "Compilation should succeed: " + result.errors());

        VirtualCpu cpu = runCpu(result.bytecode(), 1000);

        assertEquals(VirtualCpu.State.HALTED, cpu.getState());
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("12")),
                "Terminal should output 12: " + cpu.getTerminalOutput());
    }

    @Test
    public void testGlobalsAndLocals() {
        String code = """
                import <lib/io>

                global = "contents"
                local scoped = "local_contents"

                func hello()
                    print(global)
                    print(scoped)
                end

                func main()
                    hello()
                end
                """;

        TestScc.CompileResult result = TestScc.compileN2(code);
        assertTrue(result.success(), "Compilation should succeed: " + result.errors());

        VirtualCpu cpu = runCpu(result.bytecode(), 500);

        assertEquals(VirtualCpu.State.HALTED, cpu.getState());
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("contents")),
                "Terminal should contain 'contents': " + cpu.getTerminalOutput());
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("local_contents")),
                "Terminal should contain 'local_contents': " + cpu.getTerminalOutput());
    }

    @Test
    public void testListsAndMaps() {
        String code = """
                import <lib/io>

                func main()
                    local list = [10, 20, 30]
                    local map = {1: 100, 2: 200}
                    print(list[1])
                end
                """;

        TestScc.CompileResult result = TestScc.compileN2(code);
        assertTrue(result.success(), "Compilation should succeed: " + result.errors());

        VirtualCpu cpu = runCpu(result.bytecode(), 500);

        assertEquals(VirtualCpu.State.HALTED, cpu.getState());
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("20")),
                "Terminal should print list[1] which is 20: " + cpu.getTerminalOutput());
    }

    @Test
    public void testSystemLibraryImports() {
        String code = """
                import <lib/math>
                from <lib/io> import print

                func main()
                    local r = sqrt(16)
                    print(r)
                end
                """;

        TestScc.CompileResult result = TestScc.compileN2(code);
        assertTrue(result.success(), "Compilation should succeed: " + result.errors());

        VirtualCpu cpu = runCpu(result.bytecode(), 500);

        assertEquals(VirtualCpu.State.HALTED, cpu.getState());
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("4")),
                "Terminal should print sqrt(16) = 4: " + cpu.getTerminalOutput());
    }

    @Test
    public void testProjectImportWithQuotes() {
        Map<String, List<String>> files = Map.of(
                "main.n2", List.of(
                        "import <lib/io>",
                        "import \"player.n2\"",
                        "",
                        "func main()",
                        "    local p = Player(\"Steve\")",
                        "    p.speak()",
                        "end"
                ),
                "player.n2", List.of(
                        "import <lib/io>",
                        "",
                        "class Player {",
                        "    func init(name)",
                        "        this.name = name",
                        "    end",
                        "    func speak()",
                        "        print(this.name)",
                        "    end",
                        "}"
                )
        );

        TestScc.CompileResult result = TestScc.compileN2Project(files, "main.n2");
        assertTrue(result.success(), "Project compilation should succeed: " + result.errors());

        VirtualCpu cpu = runCpu(result.bytecode(), 800);

        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), "CPU Error: " + cpu.getErrorMessage());
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("Steve")),
                "Terminal should contain 'Steve': " + cpu.getTerminalOutput());
    }

    @Test
    void bundledLibraryAliasWorksInAStandaloneProgram() {
        var result = TestScc.compileN2("""
                import <std> as Console
                import <DeviceKit> as Device
                func main()
                    Console.print(Device.PERIPHERAL_NORTH)
                    Device.peripheral_wrap(Device.PERIPHERAL_NORTH)
                end
                """);
        assertTrue(result.success(), result.errors().toString());
        var cpu = runCpu(result.bytecode(), 800);
        assertTrue(cpu.getTerminalOutput().contains("2"));
        var request = cpu.getPeripheralBus().pendingRequest();
        assertNotNull(request);
        assertEquals(2, request.side());
        assertTrue(result.requiredInstructions().contains("PWRAP"));

        var unqualified = TestScc.compileN2("import <DeviceKit> as Device\nperipheral_wrap(2)");
        assertFalse(unqualified.success());
    }

    @Test
    void bundledLibraryAliasesAreFileLocalInProjects() {
        var files = Map.of("main.n2", """
                import <std> as Library
                import "helper" as Helper
                Library.print(Helper.getPort())
                """.lines().toList(), "helper.n2", """
                import <DeviceKit> as Library
                func getPort()
                    return Library.PERIPHERAL_NORTH
                end
                """.lines().toList());
        var result = TestScc.compileN2Project(files, "main.n2");
        assertTrue(result.success(), result.errors().toString());
        assertTrue(runCpu(result.bytecode(), 800).getTerminalOutput().contains("2"));
    }

    @Test
    void moduleAliasesKeepExportsSeparateAndShareStateAcrossAliases() {
        var files = Map.of(
                "main.n2", """
                        import <std>
                        import "modules/counter" as Left
                        import "modules/counter" as Same
                        import "other" as Right
                        func main()
                            Left.count = 40
                            print(Left.bump())
                            print(Same.count)
                            print(Right.bump())
                        end
                        """.lines().toList(),
                "modules/counter.n2", """
                        import "step" as Helper
                        global count = 1
                        func bump()
                            count += Helper.step()
                            return count
                        end
                        """.lines().toList(),
                "modules/step.n2", List.of("func step()", "return 2", "end"),
                "other.n2", List.of("global count = 90", "func bump()", "count += 1", "return count", "end")
        );
        var result = TestScc.compileN2Project(files, "main.n2");
        assertTrue(result.success(), result.errors().toString());
        var cpu = runCpu(result.bytecode(), 800);
        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
        assertEquals(List.of("42", "42", "91", "[EXECUTION HALTED]"), cpu.getTerminalOutput());
    }

    @Test
    void moduleAliasCanConstructAnExportedClass() {
        var files = Map.of("main.n2", """
                import <std>
                import "widgets" as Widgets
                func main()
                    local first = new Widgets.Widget(7)
                    local second = Widgets.Widget(11)
                    print(first.read() + second.read())
                end
                """.lines().toList(), "widgets.n2", """
                class Widget {
                    func init(value)
                        this.value = value
                    end
                    func read()
                        return this.value
                    end
                }
                """.lines().toList());
        var result = TestScc.compileN2Project(files, "main.n2");
        assertTrue(result.success(), result.errors().toString());
        var cpu = runCpu(result.bytecode(), 800);
        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
        assertTrue(cpu.getTerminalOutput().contains("18"));
    }

    @Test
    void moduleAliasReportsAnUnknownExportInTheImportingFile() {
        var files = Map.of("main.n2", List.of("import \"helper\" as Helper", "Helper.missing()"),
                "helper.n2", List.of("global value = 1"));
        var result = TestScc.compileN2Project(files, "main.n2");
        assertFalse(result.success());
        assertTrue(result.errors().stream().anyMatch(error -> error.contains("main.n2") && error.contains("missing")), result.errors().toString());
    }

    @Test
    public void testRejectionOfAngleBracketsForProjectFiles() {
        String invalidCode = """
                import <player.n2>

                func main()
                end
                """;

        TestScc.CompileResult result = TestScc.compileN2(invalidCode);
        assertFalse(result.success(), "Should reject non-system import using angle brackets");
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("quotes") || e.contains("system")),
                "Error should suggest using quotes: " + result.errors());
    }

    @Test
    public void testFromImportWithQuotes() {
        Map<String, List<String>> files = Map.of(
                "main.n2", List.of(
                        "import <lib/io>",
                        "from \"math_utils.n2\" import doubleValue",
                        "",
                        "func main()",
                        "    local x = doubleValue(21)",
                        "    print(x)",
                        "end"
                ),
                "math_utils.n2", List.of(
                        "func doubleValue(n)",
                        "    return n * 2",
                        "end"
                )
        );

        TestScc.CompileResult result = TestScc.compileN2Project(files, "main.n2");
        assertTrue(result.success(), "Project compilation should succeed: " + result.errors());

        VirtualCpu cpu = runCpu(result.bytecode(), 500);

        assertEquals(VirtualCpu.State.HALTED, cpu.getState());
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("42")),
                "Terminal should contain 42: " + cpu.getTerminalOutput());
    }

    @Test
    public void testStandardLibrariesRenamed() {
        String code = """
                import <std>
                import <math>
                import <Glass>
                import <AudioKit>
                import <DeviceKit>
                import <GameController>

                func main()
                    local c = clamp(15, 0, 10)
                    local s = sqrt(25)
                    print(c)
                    print(s)
                    print(KEY_SPACE)
                    print(GC_BUTTON_A)
                end
                """;

        TestScc.CompileResult result = TestScc.compileN2(code);
        assertTrue(result.success(), "Compilation should succeed with new library names: " + result.errors());

        VirtualCpu cpu = runCpu(result.bytecode(), 1000);
        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), "CPU Error: " + cpu.getErrorMessage());
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("10")), "Should output clamped value 10");
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("5")), "Should output sqrt 5");
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("32")), "Should output KEY_SPACE 32");
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("128")), "Should output GC_BUTTON_A 128");
    }

    @Test
    public void testKeyboardAndGamepadHandling() {
        String code = """
                import <std>
                import <DeviceKit>
                import <GameController>

                func main()
                    local hasK = key_available()
                    print(hasK)
                    local k = read_key()
                    print(k)
                    local pad = poll_gamepad(0)
                    local btnA = gc_button_south(0)
                    print(btnA)
                end
                """;

        TestScc.CompileResult result = TestScc.compileN2(code);
        assertTrue(result.success(), "Compilation should succeed: " + result.errors());

        VirtualCpu cpu = new VirtualCpu();
        cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 65536, result.bytecode(), false, 0);
        cpu.powerOn();
        cpu.queueKeyboardInterrupt(65); // ASCII 'A'
        cpu.setPadState(0, 0x0040); // GC_BUTTON_SOUTH / PAD_B pressed
        for (int i = 0; i < 1000 && cpu.getState() == VirtualCpu.State.RUNNING; i++) {
            cpu.step();
        }

        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), "CPU Error: " + cpu.getErrorMessage());
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("1")), "has_key should return 1");
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("65")), "read_key should return 65 ('A')");
        assertTrue(cpu.getTerminalOutput().stream().anyMatch(l -> l.contains("1")), "gc_button_south should return 1");
    }

    @Test
    public void testPcallSuccessAndError() {
        String code = """
                import <std>

                func divide(a, b)
                    if b == 99 then
                        error(404)
                    end
                    return a / b
                end

                func main()
                    local ok1, res1 = pcall(divide, 100, 5)
                    print(ok1)
                    print(res1)

                    local ok2, err2 = pcall(divide, 100, 0)
                    print(ok2)

                    local ok3, err3 = pcall(divide, 100, 99)
                    print(ok3)
                    print(err3)
                end
                """;

        TestScc.CompileResult result = TestScc.compileN2(code);
        assertTrue(result.success(), "Compilation should succeed: " + result.errors());

        VirtualCpu cpu = runCpu(result.bytecode(), 2000);
        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), "CPU Error: " + cpu.getErrorMessage());
        List<String> out = cpu.getTerminalOutput();
        assertTrue(out.stream().anyMatch(l -> l.contains("20")), "Successful pcall should return 20: " + out);
        assertTrue(out.stream().anyMatch(l -> l.contains("404")), "Failed pcall with error(404) should unpack 404: " + out);
    }

    @Test
    public void testGlassScrollCopyClipAndExtendedBlit() {
        String code = """
                import <Glass>

                func main()
                    fb_mode(1)
                    fb_clear(COLOR_BLACK)

                    // Paint a stripe on the left and scroll it right with custom fill color
                    fb_rect(20, 20, 4, 8, COLOR_GREEN)
                    fb_scroll_fill(20, 20, 20, 8, 6, 0, COLOR_RED)

                    // Copy scrolled stripe cleanly using copy_rect
                    fb_copy(26, 20, 4, 8, 50, 20)

                    // Verify clip bounds protect exterior pixels
                    fb_clip(60, 60, 4, 4)
                    fb_rect(58, 58, 10, 10, COLOR_CYAN)
                    fb_reset_clip()

                    // Allocate 2x2 sprite in RAM: [transparent, white; blue, green] (N2 lists store elements at +2)
                    local sprite = [COLOR_TRANSPARENT, COLOR_WHITE, COLOR_BLUE, COLOR_GREEN]
                    fb_rect(100, 100, 8, 8, COLOR_YELLOW)
                    fb_blit_scaled(100, 100, 4, 4, sprite + 2, 2, 2, BLIT_NONE)
                    fb_blit_ex(120, 100, 2, 2, sprite + 2, 2, 0, 0, 2, 2, BLIT_FLIP_X | BLIT_OPAQUE)
                    fb_swap()
                end
                """;

        TestScc.CompileResult result = TestScc.compileN2(code);
        assertTrue(result.success(), "Compilation should succeed: " + result.errors());

        VirtualCpu cpu = runCpu(result.bytecode(), 4000);
        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), "CPU Error: " + cpu.getErrorMessage());

        int[] fb = cpu.getFramebuffer();
        // Exposed left strip [20..26, 20..28] filled with COLOR_RED (0xFFFF0000)
        assertEquals(0xFFFF0000, fb[20 * VirtualCpu.FB_WIDTH + 20]);
        // Shifted green stripe [26..30, 20..28] is COLOR_GREEN (0xFF00FF00)
        assertEquals(0xFF00FF00, fb[20 * VirtualCpu.FB_WIDTH + 26]);
        // Copied stripe at x=50 is COLOR_GREEN
        assertEquals(0xFF00FF00, fb[20 * VirtualCpu.FB_WIDTH + 50]);

        // Clip check: (59,59) untouched BLACK, (60,60) CYAN, (64,64) untouched BLACK
        assertEquals(0xFF000000, fb[59 * VirtualCpu.FB_WIDTH + 59]);
        assertEquals(0xFF00FFFF, fb[60 * VirtualCpu.FB_WIDTH + 60]);
        assertEquals(0xFF000000, fb[64 * VirtualCpu.FB_WIDTH + 64]);

        // Scaled 2x2->4x4 blit at (100,100) preserved yellow under top-left COLOR_TRANSPARENT!
        assertEquals(0xFFFFFF00, fb[100 * VirtualCpu.FB_WIDTH + 100]);
        assertEquals(0xFFFFFFFF, fb[100 * VirtualCpu.FB_WIDTH + 102]);
        assertEquals(0xFF0000FF, fb[102 * VirtualCpu.FB_WIDTH + 100]);
        assertEquals(0xFF00FF00, fb[102 * VirtualCpu.FB_WIDTH + 102]);

        // BLIT_FLIP_X | BLIT_OPAQUE at (120,100): top-left = white, top-right = forced opaque 0xFF000000
        assertEquals(0xFFFFFFFF, fb[100 * VirtualCpu.FB_WIDTH + 120]);
        assertEquals(0xFF000000, fb[100 * VirtualCpu.FB_WIDTH + 121]);
    }
}
