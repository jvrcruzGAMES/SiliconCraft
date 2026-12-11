package games.jvrcruz.siliconcraft.vm;

import java.util.*;

/**
 * Hardware ISA registry for SiliconCraft chips, SoCs, and virtual CPUs.
 */
public final class InstructionSet {
    private InstructionSet() {}

    public static final List<String> ALL_INSTRUCTIONS = List.of(
            // Flow & Control
            "NOP", "HLT", "JMP", "JZ", "JNZ", "JS", "JNS", "JL", "JLE", "JG", "JGE", "CALL", "RET",
            // Data movement & Stack
            "MOV", "PUSH", "POP",
            // Arithmetic & Logic
            "ADD", "SUB", "MUL", "DIV", "MOD", "INC", "DEC", "CMP", "AND", "OR", "XOR", "NOT", "SHL", "SHR",
            // I/O & System / BIOS
            "OUT", "OUTC", "OUTH", "CLS", "SLEEP", "TIME", "RAND", "INPAD", "INAXIS",
            // Storage (multi-drive & read-only ROMFS)
            "SSIZE", "SREAD", "SWRITE", "SBLKR", "SBLKW", "SCOUNT", "SSEL", "SDRV", "SEXEC",
            "RSIZE", "RREAD", "RBLKR",
            // Framebuffer / Graphics
            "FBMODE", "FBSET", "FBGET", "FBCLR", "FBRECT", "FBLINE", "FBLIT", "FBSWAP", "FBWIDTH", "FBHEIGHT",
            "FBSCROLL", "FBCOPY_RECT", "FBCLIP", "FBLITX",
            // Audio Buffer & Sound
            "APUSH", "ABUFW", "ACLR", "ASTAT", "ATONE", "APLAY",
            // Adjacent peripherals
            "PINFO", "PWRAP", "PCALL", "PCALLS", "PSTATUS", "PRESULT", "PLEN", "PRESULTS", "PSCAN", "GALLOC",
            // Server network
            "NOPEN", "NSEND", "NRECV", "NCLOSE", "NHTTP", "NSTATUS", "NLEN", "NRESULT", "NWSOPEN", "NWSTEXT", "NTLS", "NHTTP3", "NLISTEN", "NACCEPT", "NRESPOND", "NREADY", "NUTF8", "NRESPONDT",
            // Interrupts & Exceptions
            "IVEC", "IRET", "CLI", "STI", "INT", "TIMER", "VBLANK"
    );

    public static final Set<String> ALL_INSTRUCTIONS_SET = Set.copyOf(ALL_INSTRUCTIONS);

    public static List<String> getMissingInstructions(Set<String> required, Collection<String> supported) {
        List<String> missing = new ArrayList<>();
        if (required == null || required.isEmpty()) {
            return missing;
        }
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
}
