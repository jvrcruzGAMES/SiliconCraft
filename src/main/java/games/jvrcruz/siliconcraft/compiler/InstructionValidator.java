package games.jvrcruz.siliconcraft.compiler;

import games.jvrcruz.siliconcraft.vm.BinaryBytecode;

import java.util.*;

public class InstructionValidator {
    public static final List<String> ALL_INSTRUCTIONS = List.of(
            // Flow & Control
            "NOP", "HLT", "JMP", "JZ", "JNZ", "JS", "JNS", "JL", "JLE", "JG", "JGE", "CALL", "RET",
            // Data movement & Stack
            "MOV", "PUSH", "POP",
            // Arithmetic & Logic
            "ADD", "SUB", "MUL", "DIV", "MOD", "INC", "DEC", "CMP", "AND", "OR", "XOR", "NOT", "SHL", "SHR",
            // I/O & System / BIOS
            "OUT", "OUTC", "OUTH", "CLS", "SLEEP", "TIME", "RAND", "INPAD", "INAXIS",
            // Storage (multi-drive)
            "SSIZE", "SREAD", "SWRITE", "SBLKR", "SBLKW", "SCOUNT", "SSEL", "SDRV", "SEXEC",
            // Framebuffer / Graphics
            "FBMODE", "FBSET", "FBGET", "FBCLR", "FBRECT", "FBLINE", "FBLIT", "FBSWAP", "FBWIDTH", "FBHEIGHT",
            // GPU & Graphics Handler
            "GFXSEL", "GFXSTAT", "GPUCLR", "GPURECT", "GPULINE", "GPUCIRC", "GPUTRI", "GPUVRAM", "GPUBLIT", "GPUSWAP", "GPUSYNC",
            // ROMFS (read-only package filesystem)
            "RFSCOUNT", "RFSOPEN", "RFSSIZE", "RFSNAME", "RFSREAD",
            // Game Engine (sprites, 2D physics/camera, 3D scene/rasterizer, fixed-point trig, frame loop)
            "GSPRITE", "G2D", "G3D", "GMATH", "GFRAME",
            // Audio Buffer & Sound
            "APUSH", "ABUFW", "ACLR", "ASTAT", "ATONE", "APLAY",
            // Adjacent peripherals
            "PINFO", "PWRAP", "PCALL", "PCALLS", "PSTATUS", "PRESULT", "PLEN", "PRESULTS", "PSCAN", "GALLOC",
            // Server network
            "NOPEN", "NSEND", "NRECV", "NCLOSE", "NHTTP", "NSTATUS", "NLEN", "NRESULT", "NWSOPEN", "NWSTEXT", "NTLS", "NHTTP3", "NLISTEN", "NACCEPT", "NRESPOND", "NREADY", "NUTF8", "NRESPONDT",
            // Interrupts & Exceptions
            "IVEC", "IRET", "CLI", "STI", "INT", "TIMER", "VBLANK"
    );
    public static final Set<String> ALL_INSTRUCTIONS_SET = new HashSet<>(ALL_INSTRUCTIONS);

    public static final List<String> GPU_INSTRUCTIONS = List.of(
            "FBMODE", "FBSET", "FBGET", "FBCLR", "FBRECT", "FBLINE", "FBLIT", "FBSWAP", "FBWIDTH", "FBHEIGHT",
            "GPUCLR", "GPURECT", "GPULINE", "GPUCIRC", "GPUTRI", "GPUVRAM", "GPUBLIT", "GPUSWAP", "GPUSYNC"
    );
    public static final Set<String> GPU_INSTRUCTIONS_SET = new HashSet<>(GPU_INSTRUCTIONS);

    // Static Assembler Directives (processed by assembler/loader, do not require CPU silicon opcodes)
    public static final Set<String> ASSEMBLER_DIRECTIVES = Set.of(
            "ORG", "DB", "DW", "DL", "INCBIN"
    );
    public static final Set<String> ALL_DIRECTIVES_SET = new HashSet<>(ASSEMBLER_DIRECTIVES);

    public static Set<String> getRequiredInstructions(byte[] binaryBytecode) {
        return BinaryBytecode.getRequiredInstructions(binaryBytecode);
    }

    public static Set<String> getRequiredInstructions(List<String> assemblyLines) {
        Set<String> required = new LinkedHashSet<>();
        if (assemblyLines == null) return required;

        for (String raw : assemblyLines) {
            String line = stripComments(raw).trim();
            if (line.isEmpty() || line.endsWith(":")) {
                continue;
            }
            int space = line.indexOf(' ');
            String opcode = (space == -1 ? line : line.substring(0, space)).toUpperCase(Locale.ROOT).trim();
            if (ASSEMBLER_DIRECTIVES.contains(opcode)) {
                continue;
            }
            if (ALL_INSTRUCTIONS_SET.contains(opcode)) {
                required.add(opcode);
            }
        }
        return required;
    }

    public static List<String> getMissingInstructions(Set<String> required, List<String> supported) {
        List<String> missing = new ArrayList<>();
        Set<String> supportedSet = new HashSet<>();
        if (supported != null) {
            for (String s : supported) {
                supportedSet.add(s.toUpperCase(Locale.ROOT).trim());
            }
        }

        for (String req : required) {
            if (!supportedSet.contains(req.toUpperCase(Locale.ROOT).trim())) {
                missing.add(req);
            }
        }
        return missing;
    }

    public static String stripComments(String line) {
        if (line == null) return "";
        int semi = line.indexOf(';');
        int slash = line.indexOf("//");
        int hash = line.indexOf('#');

        int cutoff = -1;
        if (semi != -1) cutoff = semi;
        if (slash != -1 && (cutoff == -1 || slash < cutoff)) cutoff = slash;
        if (hash != -1 && (cutoff == -1 || hash < cutoff)) cutoff = hash;

        return (cutoff == -1) ? line : line.substring(0, cutoff);
    }
}
