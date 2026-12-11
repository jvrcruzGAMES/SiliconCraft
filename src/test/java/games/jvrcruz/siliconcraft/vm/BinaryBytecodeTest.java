package games.jvrcruz.siliconcraft.vm;

import games.jvrcruz.siliconcraft.TestScc;
import games.jvrcruz.siliconcraft.blockentity.ComputerBlockEntity;
import games.jvrcruz.siliconcraft.data.ProgramEntry;
import games.jvrcruz.siliconcraft.data.ProgramSavedData;
import games.jvrcruz.siliconcraft.data.RomData;
import games.jvrcruz.siliconcraft.data.ScProjectFile;
import games.jvrcruz.siliconcraft.data.SocData;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

public class BinaryBytecodeTest {

    @Test
    void instructionsAreFixed64BitWordsAndDecodeAcrossAllFormats() {
        var asm = TestScc.assemble(List.of(
                "NOP",
                "MOV A, 0x12345678",
                "MOV [100], -42",
                "MOV [0x123456], 0x01020304",
                "OUT \"Line\"",
                "OUTH \"Hi\", 0",
                "FBRECT 10, 20, 30, 40, 0xFF112233",
                "HLT"
        ));
        assertTrue(asm.success(), asm.errors().toString());
        byte[] scbc = asm.bytecode();
        assertTrue(BinaryBytecode.isScbc(scbc));

        ByteBuffer buf = ByteBuffer.wrap(scbc).order(ByteOrder.LITTLE_ENDIAN);
        byte[] magic = new byte[4];
        buf.get(magic);
        assertEquals("SCBC", new String(magic, StandardCharsets.US_ASCII));
        assertEquals(BinaryBytecode.VERSION, Short.toUnsignedInt(buf.getShort()));
        buf.getShort(); // flags
        int instrCount = buf.getInt();
        assertEquals(8, instrCount);

        BinaryBytecode.ProgramImage img = BinaryBytecode.decodeScbc(scbc);
        assertEquals(8, img.code().length);
        assertEquals(8, BinaryBytecode.getInstructionCount(scbc));

        long w0 = img.code()[0];
        long w1 = img.code()[1];
        long w2 = img.code()[2];
        long w3 = img.code()[3];
        long w4 = img.code()[4];
        long w5 = img.code()[5];
        long w6 = img.code()[6];
        long w7 = img.code()[7];

        assertEquals(BinaryBytecode.OP_NOP, BinaryBytecode.extractOpcode(w0));
        assertEquals(BinaryBytecode.FMT_0, BinaryBytecode.extractFormat(w0));

        assertEquals(BinaryBytecode.OP_MOV, BinaryBytecode.extractOpcode(w1));
        assertEquals(BinaryBytecode.FMT_0, BinaryBytecode.extractFormat(w1));
        assertEquals(0x12345678, BinaryBytecode.extractImm32(w1));

        assertEquals(BinaryBytecode.OP_MOV, BinaryBytecode.extractOpcode(w2));
        assertEquals(BinaryBytecode.FMT_1, BinaryBytecode.extractFormat(w2));
        assertEquals(100, BinaryBytecode.extractFmt1Val0(w2));
        assertEquals(-42, BinaryBytecode.extractFmt1Val1(w2));

        // Huge 2-operand immediates spill to FMT_3 + .ext
        assertEquals(BinaryBytecode.OP_MOV, BinaryBytecode.extractOpcode(w3));
        assertEquals(BinaryBytecode.FMT_3, BinaryBytecode.extractFormat(w3));

        // OUT sets FMT_2 newline flag=1; OUTH "Hi", 0 clears newline flag=0
        assertEquals(BinaryBytecode.OP_OUT, BinaryBytecode.extractOpcode(w4));
        assertEquals(BinaryBytecode.FMT_2, BinaryBytecode.extractFormat(w4));
        assertEquals(1, BinaryBytecode.extractFlags(w4));
        assertEquals("Line", img.rodata()[BinaryBytecode.extractImm32(w4)]);

        assertEquals(BinaryBytecode.OP_OUTH, BinaryBytecode.extractOpcode(w5));
        assertEquals(BinaryBytecode.FMT_2, BinaryBytecode.extractFormat(w5));
        assertEquals(0, BinaryBytecode.extractFlags(w5));
        assertEquals("Hi", img.rodata()[BinaryBytecode.extractImm32(w5)]);

        // 5-operand FBRECT uses FMT_3 + .ext
        assertEquals(BinaryBytecode.OP_FBRECT, BinaryBytecode.extractOpcode(w6));
        assertEquals(BinaryBytecode.FMT_3, BinaryBytecode.extractFormat(w6));
        assertEquals(5, BinaryBytecode.extractFlags(w6));

        assertEquals(BinaryBytecode.OP_HLT, BinaryBytecode.extractOpcode(w7));
        assertEquals(Set.of("NOP", "MOV", "OUT", "OUTH", "FBRECT", "HLT"),
                BinaryBytecode.getRequiredInstructions(scbc));
    }

    @Test
    void dataDirectivesAndIncbinPopulateRamOnReset(@TempDir Path tmp) throws Exception {
        Files.write(tmp.resolve("blob.bin"), new byte[]{(byte) 0xAB, 0x05});
        Path asmFile = tmp.resolve("data_test.asm");
        Files.write(asmFile, List.of(
                "ORG 120",
                "DB 10, \"OK\"",
                "DW 0x1234",
                "DL 0x11223344",
                "INCBIN \"blob.bin\"",
                "MOV A, [120]",
                "OUT A",
                "MOV B, [125]",
                "OUT B",
                "HLT"
        ));
        var asm = TestScc.assembleFile(asmFile);
        assertTrue(asm.success(), asm.errors().toString());

        VirtualCpu cpu = new VirtualCpu();
        cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 512, asm.bytecode(), false, 0);
        // Corrupt RAM then reset -> static data segments re-initialize
        cpu.getRam()[120] = 999;
        cpu.reset();
        cpu.powerOn();
        cpu.tick(100);

        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
        assertEquals(10, cpu.getRam()[120]);
        assertEquals('O', cpu.getRam()[121]);
        assertEquals('K', cpu.getRam()[122]);
        assertEquals(0x34, cpu.getRam()[123]);
        assertEquals(0x12, cpu.getRam()[124]);
        // DL encodes a 24-bit word (3 bytes little-endian)
        assertEquals(0x44, cpu.getRam()[125]);
        assertEquals(0x33, cpu.getRam()[126]);
        assertEquals(0x22, cpu.getRam()[127]);
        assertEquals(0xAB, cpu.getRam()[128]);
        assertEquals(0x05, cpu.getRam()[129]);
        assertEquals(List.of("10", "68", "[EXECUTION HALTED]"), cpu.getTerminalOutput());
    }

    @Test
    void sexecRunsRawScbcBinaryFromStorageDrive() {
        var child = TestScc.assemble(List.of(
                "MOV A, 77",
                "OUT A",
                "HLT"
        ));
        assertTrue(child.success(), child.errors().toString());

        var boot = TestScc.assemble(List.of(
                "SEXEC 0",
                "HLT"
        ));
        assertTrue(boot.success(), boot.errors().toString());

        VirtualCpu cpu = new VirtualCpu();
        cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 1024, boot.bytecode(), false, 1024);
        cpu.setDriveBinary(0, child.bytecode());
        cpu.powerOn();
        cpu.tick(100);

        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
        assertEquals(77, cpu.getRegA());
        assertTrue(cpu.getTerminalOutput().contains("77"));
    }

    @Test
    void programSavedDataDefaultsAndBinaryRoundtripWorkWithoutBuiltInCompiler() {
        var compiled = TestScc.assemble(List.of(
                "MOV A, 123",
                "OUT A",
                "HLT"
        ));
        assertTrue(compiled.success(), compiled.errors().toString());

        CompoundTag savedTag = new CompoundTag();
        savedTag.putBoolean("DefaultsInitialized", true);

        CompoundTag binaryEntry = new CompoundTag();
        binaryEntry.putString("Id", "bin_prog");
        binaryEntry.putString("Name", "bin.sc");
        binaryEntry.putString("ArchName", "ASM");
        binaryEntry.putByteArray("Bytecode", compiled.bytecode());

        ListTag list = new ListTag();
        list.add(binaryEntry);
        savedTag.put("Programs", list);

        ProgramSavedData loaded = ProgramSavedData.load(savedTag, RegistryAccess.EMPTY);
        assertEquals(1, loaded.getPrograms().size());
        ProgramEntry roundtripped = loaded.getPrograms().getFirst();
        assertTrue(BinaryBytecode.isScbc(roundtripped.bytecode()));
        assertEquals(3, roundtripped.getInstructionCount());

        CompoundTag reSaved = loaded.save(new CompoundTag(), RegistryAccess.EMPTY);
        ProgramSavedData reloaded = ProgramSavedData.load(reSaved, RegistryAccess.EMPTY);
        assertArrayEquals(roundtripped.bytecode(), reloaded.getPrograms().getFirst().bytecode());

        VirtualCpu cpu = new VirtualCpu();
        cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 512, reloaded.getPrograms().getFirst().bytecode(), false, 0);
        cpu.powerOn();
        cpu.tick(50);
        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
        assertTrue(cpu.getTerminalOutput().contains("123"));

        // Default demo programs encode to valid 64-bit SCBC binary and run cleanly
        ProgramSavedData defaults = new ProgramSavedData();
        assertEquals(2, defaults.getPrograms().size());
        for (ProgramEntry entry : defaults.getPrograms()) {
            assertTrue(BinaryBytecode.isScbc(entry.bytecode()));
            VirtualCpu demoCpu = new VirtualCpu();
            demoCpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 512, entry.bytecode(), false, 0);
            demoCpu.powerOn();
            demoCpu.tick(200);
            assertEquals(VirtualCpu.State.HALTED, demoCpu.getState(), demoCpu.getErrorMessage());
        }
        ProgramEntry counter = defaults.getPrograms().get(0);
        VirtualCpu counterCpu = new VirtualCpu();
        counterCpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 512, counter.bytecode(), false, 0);
        counterCpu.powerOn();
        counterCpu.tick(200);
        assertEquals(List.of("5", "4", "3", "2", "1", "Liftoff!", "[EXECUTION HALTED]"), counterCpu.getTerminalOutput());

        // SocData binary BIOS NBT round-trip
        var biosAsm = TestScc.assemble(List.of("MOV B, 99", "HLT"));
        assertTrue(biosAsm.success(), biosAsm.errors().toString());
        CompoundTag socTag = new CompoundTag();
        socTag.putByteArray("BiosBinary", biosAsm.bytecode());
        socTag.putInt("RamCapacity", 4096);
        socTag.put("Instructions", new ListTag());
        SocData restoredSoc = deserializeSocViaReflection(socTag);
        assertTrue(BinaryBytecode.isScbc(restoredSoc.bios()));
        assertEquals(2, restoredSoc.getBiosInstructionCount());

        // Legacy text-only NBT tags gracefully yield empty bytecode without throwing
        CompoundTag legacyTag = new CompoundTag();
        ListTag biosLines = new ListTag();
        biosLines.add(StringTag.valueOf("MOV B, 99"));
        legacyTag.put("Bios", biosLines);
        legacyTag.putInt("RamCapacity", 4096);
        legacyTag.put("Instructions", new ListTag());
        SocData legacySoc = deserializeSocViaReflection(legacyTag);
        assertEquals(0, legacySoc.bios().length);

        // RomData binary wrapper check
        RomData rom = new RomData(roundtripped.bytecode());
        assertEquals(3, rom.getInstructionCount());
        assertTrue(rom.bytecode().length > 0);
        assertEquals(0, RomData.EMPTY.bytecode().length);
    }

    @Test
    void rustCompilerEmitsValid64BitBinaryAndScPackageExecutedInJava(@TempDir Path tmp) throws Exception {
        Path releaseBin = TestScc.findSccBinary();

        String asmSrc = """
                MOV A, 12
                MOV B, 30
                ADD A, B
                OUT "Sum=", 0
                OUTH A
                HLT
                """;
        Path asmFile = tmp.resolve("parity.asm");
        Path asmScFile = tmp.resolve("parity.sc");
        Path asmObjFile = tmp.resolve("parity.o");
        Files.writeString(asmFile, asmSrc);

        Process asmProc = new ProcessBuilder(
                releaseBin.toString(),
                "asm",
                asmFile.toString(),
                "--emit-bytecode", asmObjFile.toString(),
                "-o", asmScFile.toString(),
                "-q"
        ).redirectErrorStream(true).start();
        String asmProcOut = new String(asmProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, asmProc.waitFor(), "scc asm failed: " + asmProcOut);

        byte[] rustObj = Files.readAllBytes(asmObjFile);
        byte[] rustSc = Files.readAllBytes(asmScFile);

        ScProjectFile.ParsedProject parsedAsmSc = ScProjectFile.parseBytes(rustSc, null);
        assertTrue(parsedAsmSc.hasMetadata());
        assertEquals(3, parsedAsmSc.manifest().sections().size());
        assertEquals(ScProjectFile.SECTION_MANIFEST, parsedAsmSc.manifest().sections().get(0).id());
        assertEquals(0, parsedAsmSc.manifest().sections().get(0).offset());
        assertEquals(ScProjectFile.SECTION_METADATA, parsedAsmSc.manifest().sections().get(1).id());
        assertEquals(ScProjectFile.SECTION_PROGRAM, parsedAsmSc.manifest().sections().get(2).id());
        assertArrayEquals(rustObj, parsedAsmSc.bytecode());
        assertEquals(6, parsedAsmSc.getInstructionCount());

        // Full N2 compilation with Rust scc -> SCPK v3 (3 sections) & --no-metadata (2 sections) -> Java VirtualCpu execution
        String n2Src = """
                import <std>

                func factorial(n)
                    if n <= 1 then
                        return 1
                    end
                    return n * factorial(n - 1)
                end

                func main()
                    print(factorial(5))
                    print("rust-n2-ok")
                end
                """;
        Path n2File = tmp.resolve("fact.n2");
        Path n2ScFile = tmp.resolve("fact.sc");
        Path n2StrippedFile = tmp.resolve("fact_stripped.sc");
        Files.writeString(n2File, n2Src);

        Process n2Proc = new ProcessBuilder(
                releaseBin.toString(),
                n2File.toString(),
                "-o", n2ScFile.toString(),
                "-q"
        ).redirectErrorStream(true).start();
        String n2ProcOut = new String(n2Proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, n2Proc.waitFor(), "scc n2 build failed: " + n2ProcOut);

        Process n2StrippedProc = new ProcessBuilder(
                releaseBin.toString(),
                n2File.toString(),
                "--no-metadata",
                "-o", n2StrippedFile.toString(),
                "-q"
        ).redirectErrorStream(true).start();
        assertEquals(0, n2StrippedProc.waitFor());

        byte[] n2ScBytes = Files.readAllBytes(n2ScFile);
        ScProjectFile.ParsedProject parsedN2 = ScProjectFile.parseBytes(n2ScBytes, null);
        assertTrue(parsedN2.hasMetadata());
        assertEquals("fact.sc", parsedN2.name());
        assertEquals("N2", parsedN2.archName());
        assertTrue(parsedN2.getInstructionCount() > 0);

        byte[] strippedBytes = Files.readAllBytes(n2StrippedFile);
        ScProjectFile.ParsedProject parsedStripped = ScProjectFile.parseBytes(strippedBytes, "custom_stripped.sc");
        assertFalse(parsedStripped.hasMetadata());
        assertEquals(2, parsedStripped.manifest().sections().size());
        assertEquals("custom_stripped.sc", parsedStripped.name());
        assertArrayEquals(parsedN2.bytecode(), parsedStripped.bytecode());
        assertTrue(strippedBytes.length < n2ScBytes.length);

        VirtualCpu rustCpu = new VirtualCpu();
        rustCpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 65536, parsedN2.bytecode(), false, 0);
        rustCpu.powerOn();
        rustCpu.tick(5000);
        assertEquals(VirtualCpu.State.HALTED, rustCpu.getState(), rustCpu.getErrorMessage());
        assertEquals(List.of("120", "rust-n2-ok", "[EXECUTION HALTED]"), rustCpu.getTerminalOutput());
    }

    @Test
    void encodesAndDecodesNewFramebufferInstructionsInRustAndJava(@TempDir Path tmp) throws Exception {
        String asmSrc = """
                FBCLIP 10, 20, 200, 150
                FBSCROLL 0, 0, 960, 540, -4, 0
                FBSCROLL 10, 20, 100, 80, 2, -1, 0xFF112233
                FBCOPY_RECT 0, 0, 16, 16, 32, 32
                FBCOPY 16, 16, 8, 8, 40, 40
                FBLITX 10, 20, 32, 32, 1000, 16, 0, 0, 16, 16, 5
                FBCLIP
                HLT
                """;
        var asm = TestScc.assemble(asmSrc);
        assertTrue(asm.success(), asm.errors().toString());

        BinaryBytecode.ProgramImage image = BinaryBytecode.decodeScbc(asm.bytecode());
        assertEquals(8, image.code().length);
        assertEquals(BinaryBytecode.OP_FBCLIP, BinaryBytecode.extractOpcode(image.code()[0]));
        assertEquals(4, BinaryBytecode.extractFlags(image.code()[0]));
        assertEquals(BinaryBytecode.OP_FBSCROLL, BinaryBytecode.extractOpcode(image.code()[1]));
        assertEquals(6, BinaryBytecode.extractFlags(image.code()[1]));
        assertEquals(BinaryBytecode.OP_FBSCROLL, BinaryBytecode.extractOpcode(image.code()[2]));
        assertEquals(7, BinaryBytecode.extractFlags(image.code()[2]));
        assertEquals(BinaryBytecode.OP_FBCOPY_RECT, BinaryBytecode.extractOpcode(image.code()[3]));
        assertEquals(6, BinaryBytecode.extractFlags(image.code()[3]));
        assertEquals(BinaryBytecode.OP_FBCOPY_RECT, BinaryBytecode.extractOpcode(image.code()[4]));
        assertEquals(BinaryBytecode.OP_FBLITX, BinaryBytecode.extractOpcode(image.code()[5]));
        assertEquals(11, BinaryBytecode.extractFlags(image.code()[5]));
        assertEquals(BinaryBytecode.OP_FBCLIP, BinaryBytecode.extractOpcode(image.code()[6]));
        assertEquals(0, BinaryBytecode.extractFlags(image.code()[6]));

        assertEquals(
                Set.of("FBCLIP", "FBSCROLL", "FBCOPY_RECT", "FBLITX", "HLT"),
                BinaryBytecode.getRequiredInstructions(asm.bytecode())
        );

        String n2Src = """
                import <Glass>

                func main()
                    fb_mode(1)
                    fb_clip(0, 0, 320, 180)
                    fb_scroll(0, 0, 320, 180, -2, 0)
                    fb_scroll_fill(0, 0, 320, 180, 2, 1, COLOR_BLUE)
                    fb_copy(0, 0, 16, 16, 32, 32)
                    fb_blit_ex(10, 10, 32, 32, 2000, 16, 0, 0, 16, 16, BLIT_FLIP_X | BLIT_OPAQUE)
                    fb_blit_scaled(50, 10, 24, 24, 2000, 16, 16, BLIT_FLIP_Y)
                    fb_reset_clip()
                    fb_swap()
                end
                """;
        var n2 = TestScc.compileN2(n2Src);
        assertTrue(n2.success(), n2.errors().toString());
        assertTrue(BinaryBytecode.getRequiredInstructions(n2.bytecode()).containsAll(
                Set.of("FBMODE", "FBCLIP", "FBSCROLL", "FBCOPY_RECT", "FBLITX", "FBSWAP", "HLT")
        ));
    }

    private static SocData deserializeSocViaReflection(CompoundTag tag) throws RuntimeException {
        try {
            var method = ComputerBlockEntity.class.getDeclaredMethod("deserializeSocTag", CompoundTag.class);
            method.setAccessible(true);
            return (SocData) method.invoke(null, tag);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }
}
