package games.jvrcruz.siliconcraft.data;

import games.jvrcruz.siliconcraft.network.PayloadCompression;
import games.jvrcruz.siliconcraft.vm.BinaryBytecode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

/**
 * Parser, builder, and validator for packaged SiliconCraft {@code .scp} application bundles ({@code SCPG} v1).
 *
 * <p>Binary sections (all little-endian):
 * <ul>
 *     <li>{@code metadata} (0x0001, mandatory): package name, title, app version, author, target, architecture, and required opcode IDs.</li>
 *     <li>{@code exefs} (0x0002, mandatory): executable filesystem ({@code EXFS} v1) containing {@code main.sc} and optional extra executables.</li>
 *     <li>{@code romfs} (0x0003, optional/empty): read-only asset filesystem ({@code RMFS} v1) exposed to guest N2/ASM programs.</li>
 * </ul>
 */
public final class ScPackageFile {
    public static final byte[] MAGIC = {'S', 'C', 'P', 'G'};
    public static final byte[] EXEFS_MAGIC = {'E', 'X', 'F', 'S'};
    public static final byte[] ROMFS_MAGIC = {'R', 'M', 'F', 'S'};

    public static final int FORMAT_VERSION = 1;
    public static final int METADATA_VERSION = 1;
    public static final int EXEFS_VERSION = 1;
    public static final int ROMFS_VERSION = 1;

    public static final int FLAG_HAS_METADATA = 0x0001;
    public static final int FLAG_HAS_EXEFS = 0x0002;
    public static final int FLAG_HAS_ROMFS = 0x0004;

    public static final int SECTION_METADATA = 0x0001;
    public static final int SECTION_EXEFS = 0x0002;
    public static final int SECTION_ROMFS = 0x0003;

    public static final int MAX_NAME_LENGTH = 128;

    private static final int HEADER_SIZE = 12;
    private static final int SECTION_ENTRY_SIZE = 12;
    private static final int ROMFS_HEADER_SIZE = 16;
    private static final int ROMFS_ENTRY_SIZE = 16;

    private ScPackageFile() {}

    public record SectionEntry(int id, int flags, int offset, int size) {
        public String sectionName() {
            return switch (id) {
                case SECTION_METADATA -> "metadata";
                case SECTION_EXEFS -> "exefs";
                case SECTION_ROMFS -> "romfs";
                default -> "unknown";
            };
        }
    }

    public record PackageMetadata(
            String name,
            String title,
            String appVersion,
            String author,
            String target,
            String archName,
            int instructionCount,
            List<String> requiredInstructions
    ) {
        public PackageMetadata {
            name = name == null ? "" : name;
            title = title == null ? "" : title;
            appVersion = appVersion == null ? "" : appVersion;
            author = author == null ? "" : author;
            target = target == null ? "" : target;
            archName = archName == null ? "" : archName;
            requiredInstructions = requiredInstructions == null ? List.of() : List.copyOf(requiredInstructions);
        }
    }

    public record RomfsEntry(String path, int dataOffset, int dataSize) {}

    public record RomfsSummary(int fileCount, int totalDataBytes, List<RomfsEntry> entries) {
        public static final RomfsSummary EMPTY = new RomfsSummary(0, 0, List.of());
    }

    public record ParsedPackage(
            PackageMetadata metadata,
            Map<String, byte[]> exefsFiles,
            byte[] mainScBytes,
            ScProjectFile.ParsedProject mainProgram,
            byte[] romfs,
            RomfsSummary romfsSummary,
            List<SectionEntry> sections
    ) {
        public String name() {
            return metadata.name();
        }

        public String archName() {
            return !metadata.archName().isBlank() ? metadata.archName() : mainProgram.archName();
        }

        public byte[] bytecode() {
            return mainProgram.bytecode();
        }

        public List<String> requiredInstructions() {
            return !metadata.requiredInstructions().isEmpty()
                    ? metadata.requiredInstructions()
                    : mainProgram.requiredInstructions();
        }

        public int getInstructionCount() {
            return mainProgram.getInstructionCount();
        }

        public ProgramEntry toProgramEntry() {
            return new ProgramEntry(
                    UUID.randomUUID().toString(),
                    metadata.name(),
                    archName(),
                    bytecode(),
                    requiredInstructions(),
                    romfs
            );
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ParsedPackage other)) return false;
            return Objects.equals(metadata, other.metadata)
                    && Arrays.equals(mainScBytes, other.mainScBytes)
                    && Objects.equals(mainProgram, other.mainProgram)
                    && Arrays.equals(romfs, other.romfs)
                    && Objects.equals(romfsSummary, other.romfsSummary)
                    && Objects.equals(sections, other.sections);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(metadata, mainProgram, romfsSummary, sections);
            result = 31 * result + Arrays.hashCode(mainScBytes);
            result = 31 * result + Arrays.hashCode(romfs);
            return result;
        }
    }

    public static boolean isScpMagic(byte[] bytes) {
        return bytes != null
                && bytes.length >= MAGIC.length
                && bytes[0] == MAGIC[0]
                && bytes[1] == MAGIC[1]
                && bytes[2] == MAGIC[2]
                && bytes[3] == MAGIC[3];
    }

    public static boolean isScpPackage(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return false;
        }
        if (isScpMagic(rawBytes)) {
            return true;
        }
        if (ScProjectFile.isGzip(rawBytes)) {
            try {
                byte[] prefix = gunzipPrefix(rawBytes, 4);
                return isScpMagic(prefix);
            } catch (RuntimeException ignored) {
                return false;
            }
        }
        return false;
    }

    public static byte[] buildRomfs(Map<String, byte[]> files) {
        Map<String, byte[]> normalized = new LinkedHashMap<>();
        if (files != null) {
            for (Map.Entry<String, byte[]> entry : files.entrySet()) {
                String cleanPath = normalizeFsPath(entry.getKey());
                byte[] data = entry.getValue() == null ? new byte[0] : entry.getValue();
                if (normalized.put(cleanPath, data) != null) {
                    throw new IllegalArgumentException("Duplicate romfs entry path: " + cleanPath);
                }
            }
        }

        List<Map.Entry<String, byte[]>> sorted = new ArrayList<>(normalized.entrySet());
        sorted.sort((a, b) -> Arrays.compareUnsigned(
                a.getKey().getBytes(StandardCharsets.UTF_8),
                b.getKey().getBytes(StandardCharsets.UTF_8)
        ));

        int fileCount = sorted.size();
        int tableEnd = ROMFS_HEADER_SIZE + fileCount * ROMFS_ENTRY_SIZE;
        int cursor = tableEnd;

        int[] nameOffsets = new int[fileCount];
        int[] nameLens = new int[fileCount];
        byte[][] nameBytesList = new byte[fileCount][];
        for (int i = 0; i < fileCount; i++) {
            byte[] nb = sorted.get(i).getKey().getBytes(StandardCharsets.UTF_8);
            nameBytesList[i] = nb;
            nameOffsets[i] = cursor;
            nameLens[i] = nb.length;
            cursor += nb.length + 1; // null-terminated
        }

        int[] dataOffsets = new int[fileCount];
        int[] dataSizes = new int[fileCount];
        for (int i = 0; i < fileCount; i++) {
            byte[] db = sorted.get(i).getValue();
            dataOffsets[i] = cursor;
            dataSizes[i] = db.length;
            cursor += db.length;
        }

        ByteBuffer buf = ByteBuffer.allocate(cursor).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(ROMFS_MAGIC);
        buf.putInt(ROMFS_VERSION);
        buf.putInt(fileCount);
        buf.putInt(0);

        for (int i = 0; i < fileCount; i++) {
            buf.putInt(nameOffsets[i]);
            buf.putInt(nameLens[i]);
            buf.putInt(dataOffsets[i]);
            buf.putInt(dataSizes[i]);
        }

        for (int i = 0; i < fileCount; i++) {
            buf.put(nameBytesList[i]);
            buf.put((byte) 0);
        }

        for (int i = 0; i < fileCount; i++) {
            buf.put(sorted.get(i).getValue());
        }

        return buf.array();
    }

    public static byte[] buildExefs(Map<String, byte[]> files) {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("exefs cannot be empty (missing main.sc).");
        }
        Map<String, byte[]> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            String cleanPath = normalizeFsPath(entry.getKey());
            byte[] data = entry.getValue() == null ? new byte[0] : entry.getValue();
            if (normalized.put(cleanPath, data) != null) {
                throw new IllegalArgumentException("Duplicate exefs entry path: " + cleanPath);
            }
        }
        byte[] mainSc = normalized.get("main.sc");
        if (mainSc == null) {
            throw new IllegalArgumentException("exefs must contain 'main.sc'.");
        }
        ScProjectFile.parseBytes(mainSc, "main.sc");

        List<Map.Entry<String, byte[]>> sorted = new ArrayList<>(normalized.entrySet());
        sorted.sort(Comparator.comparing(e -> e.getKey().equals("main.sc") ? "" : e.getKey()));

        int headerSize = 12;
        int entryTableSize = 0;
        byte[][] pathBytes = new byte[sorted.size()][];
        for (int i = 0; i < sorted.size(); i++) {
            byte[] pb = sorted.get(i).getKey().getBytes(StandardCharsets.UTF_8);
            if (pb.length > 0xFFFF) {
                throw new IllegalArgumentException("exefs path too long: " + sorted.get(i).getKey());
            }
            pathBytes[i] = pb;
            entryTableSize += 2 + pb.length + 2 + 4 + 4;
        }

        int cursor = headerSize + entryTableSize;
        int[] dataOffsets = new int[sorted.size()];
        for (int i = 0; i < sorted.size(); i++) {
            dataOffsets[i] = cursor;
            cursor += sorted.get(i).getValue().length;
        }

        ByteBuffer buf = ByteBuffer.allocate(cursor).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(EXEFS_MAGIC);
        buf.putShort((short) EXEFS_VERSION);
        buf.putShort((short) 0);
        buf.putInt(sorted.size());

        for (int i = 0; i < sorted.size(); i++) {
            byte[] pb = pathBytes[i];
            byte[] payload = sorted.get(i).getValue();
            int entryFlags = sorted.get(i).getKey().toLowerCase(Locale.ROOT).endsWith(".sc") ? 0 : 1;
            buf.putShort((short) pb.length);
            buf.put(pb);
            buf.putShort((short) entryFlags);
            buf.putInt(dataOffsets[i]);
            buf.putInt(payload.length);
        }

        for (Map.Entry<String, byte[]> entry : sorted) {
            buf.put(entry.getValue());
        }
        return buf.array();
    }

    public static byte[] buildBytes(
            String name,
            String title,
            String appVersion,
            String author,
            byte[] mainScBytes,
            Map<String, byte[]> romfsFiles
    ) {
        Map<String, byte[]> exefs = new LinkedHashMap<>();
        exefs.put("main.sc", mainScBytes);
        byte[] romfsBytes = buildRomfs(romfsFiles);
        return buildBytes(name, title, appVersion, author, exefs, romfsBytes);
    }

    public static byte[] buildBytes(
            String name,
            String title,
            String appVersion,
            String author,
            Map<String, byte[]> exefsFiles,
            byte[] romfsBytes
    ) {
        byte[] exefsSection = buildExefs(exefsFiles);
        byte[] normalizedRomfs = (romfsBytes == null || romfsBytes.length == 0)
                ? buildRomfs(Map.of())
                : romfsBytes;
        validateRomfs(normalizedRomfs);

        byte[] mainSc = exefsFiles.get("main.sc");
        if (mainSc == null) {
            for (Map.Entry<String, byte[]> entry : exefsFiles.entrySet()) {
                if (normalizeFsPath(entry.getKey()).equals("main.sc")) {
                    mainSc = entry.getValue();
                    break;
                }
            }
        }
        ScProjectFile.ParsedProject parsedMain = ScProjectFile.parseBytes(mainSc, "main.sc");

        byte[] metaSection = encodeMetadataSection(
                normalizePackageName(name),
                title,
                appVersion,
                author,
                parsedMain
        );

        int sectionCount = 3;
        int directoryEnd = HEADER_SIZE + sectionCount * SECTION_ENTRY_SIZE;
        int metaOffset = directoryEnd;
        int exefsOffset = metaOffset + metaSection.length;
        int romfsOffset = exefsOffset + exefsSection.length;
        int totalSize = romfsOffset + normalizedRomfs.length;

        int flags = FLAG_HAS_METADATA | FLAG_HAS_EXEFS | FLAG_HAS_ROMFS;

        ByteBuffer buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(MAGIC);
        buf.putShort((short) FORMAT_VERSION);
        buf.putShort((short) flags);
        buf.putShort((short) sectionCount);
        buf.putShort((short) 0);

        // Section 1: metadata
        buf.putShort((short) SECTION_METADATA);
        buf.putShort((short) 0);
        buf.putInt(metaOffset);
        buf.putInt(metaSection.length);

        // Section 2: exefs
        buf.putShort((short) SECTION_EXEFS);
        buf.putShort((short) 0);
        buf.putInt(exefsOffset);
        buf.putInt(exefsSection.length);

        // Section 3: romfs
        buf.putShort((short) SECTION_ROMFS);
        buf.putShort((short) 0);
        buf.putInt(romfsOffset);
        buf.putInt(normalizedRomfs.length);

        buf.put(metaSection);
        buf.put(exefsSection);
        buf.put(normalizedRomfs);
        return buf.array();
    }

    public static ParsedPackage parseBytes(byte[] rawBytes, String fallbackName) {
        byte[] pkgBytes = unwrapPackageBytes(rawBytes);
        if (pkgBytes.length < HEADER_SIZE + 2 * SECTION_ENTRY_SIZE) {
            throw new IllegalArgumentException("Invalid .scp file: truncated header.");
        }

        ByteBuffer buf = ByteBuffer.wrap(pkgBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (byte b : MAGIC) {
            if (buf.get() != b) {
                throw new IllegalArgumentException("Invalid .scp file: expected binary SCPG v" + FORMAT_VERSION + " package.");
            }
        }

        int version = Short.toUnsignedInt(buf.getShort());
        if (version != FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported .scp format version: " + version);
        }
        buf.getShort(); // flags
        int sectionCount = Short.toUnsignedInt(buf.getShort());
        buf.getShort(); // reserved
        if (sectionCount < 2 || sectionCount > 3) {
            throw new IllegalArgumentException("Invalid .scp package: expected 2 or 3 sections, found " + sectionCount + ".");
        }

        int tableEnd = HEADER_SIZE + sectionCount * SECTION_ENTRY_SIZE;
        if (pkgBytes.length < tableEnd) {
            throw new IllegalArgumentException("Invalid .scp package: truncated section directory.");
        }

        List<SectionEntry> sections = new ArrayList<>(sectionCount);
        Set<Integer> seenIds = new LinkedHashSet<>();
        for (int i = 0; i < sectionCount; i++) {
            int id = Short.toUnsignedInt(buf.getShort());
            int secFlags = Short.toUnsignedInt(buf.getShort());
            long offsetLong = Integer.toUnsignedLong(buf.getInt());
            long sizeLong = Integer.toUnsignedLong(buf.getInt());

            if (id != SECTION_METADATA && id != SECTION_EXEFS && id != SECTION_ROMFS) {
                throw new IllegalArgumentException("Invalid .scp package: unknown section ID 0x" + Integer.toHexString(id).toUpperCase(Locale.ROOT) + ".");
            }
            if (!seenIds.add(id)) {
                throw new IllegalArgumentException("Invalid .scp package: duplicate section ID 0x" + Integer.toHexString(id).toUpperCase(Locale.ROOT) + ".");
            }
            if (offsetLong < tableEnd || offsetLong + sizeLong > pkgBytes.length) {
                throw new IllegalArgumentException("Invalid .scp package: section bounds out of range.");
            }
            if (sizeLong == 0) {
                throw new IllegalArgumentException("Invalid .scp package: section '" + id + "' cannot be empty.");
            }
            sections.add(new SectionEntry(id, secFlags, (int) offsetLong, (int) sizeLong));
        }

        for (int a = 0; a < sections.size(); a++) {
            SectionEntry sa = sections.get(a);
            long aStart = Integer.toUnsignedLong(sa.offset());
            long aEnd = aStart + Integer.toUnsignedLong(sa.size());
            for (int b = a + 1; b < sections.size(); b++) {
                SectionEntry sb = sections.get(b);
                long bStart = Integer.toUnsignedLong(sb.offset());
                long bEnd = bStart + Integer.toUnsignedLong(sb.size());
                if (aStart < bEnd && bStart < aEnd) {
                    throw new IllegalArgumentException("Invalid .scp package: overlapping sections '"
                            + sa.sectionName() + "' and '" + sb.sectionName() + "'.");
                }
            }
        }

        SectionEntry metaSec = findSection(sections, SECTION_METADATA);
        SectionEntry exefsSec = findSection(sections, SECTION_EXEFS);
        SectionEntry romfsSec = findSection(sections, SECTION_ROMFS);
        if (metaSec == null) {
            throw new IllegalArgumentException("Invalid .scp package: missing mandatory metadata section.");
        }
        if (exefsSec == null) {
            throw new IllegalArgumentException("Invalid .scp package: missing mandatory exefs section.");
        }

        byte[] exefsSlice = Arrays.copyOfRange(pkgBytes, exefsSec.offset(), exefsSec.offset() + exefsSec.size());
        Map<String, byte[]> exefsFiles = parseExefs(exefsSlice);
        byte[] mainScBytes = exefsFiles.get("main.sc");
        if (mainScBytes == null) {
            throw new IllegalArgumentException("Invalid .scp exefs: missing mandatory 'main.sc' binary.");
        }
        ScProjectFile.ParsedProject mainProgram = ScProjectFile.parseBytes(mainScBytes, "main.sc");

        byte[] metaSlice = Arrays.copyOfRange(pkgBytes, metaSec.offset(), metaSec.offset() + metaSec.size());
        PackageMetadata parsedMeta = parseMetadataSection(metaSlice, fallbackName, mainProgram);

        byte[] romfsBytes = romfsSec != null
                ? Arrays.copyOfRange(pkgBytes, romfsSec.offset(), romfsSec.offset() + romfsSec.size())
                : new byte[0];
        RomfsSummary romfsSummary = romfsBytes.length > 0 ? validateRomfs(romfsBytes) : RomfsSummary.EMPTY;

        return new ParsedPackage(parsedMeta, exefsFiles, mainScBytes, mainProgram, romfsBytes, romfsSummary, sections);
    }

    public static RomfsSummary validateRomfs(byte[] romfsBytes) {
        if (romfsBytes == null || romfsBytes.length == 0) {
            return RomfsSummary.EMPTY;
        }
        if (romfsBytes.length < ROMFS_HEADER_SIZE) {
            throw new IllegalArgumentException("Invalid romfs image: truncated header.");
        }
        ByteBuffer buf = ByteBuffer.wrap(romfsBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (byte b : ROMFS_MAGIC) {
            if (buf.get() != b) {
                throw new IllegalArgumentException("Invalid romfs image: missing RMFS magic.");
            }
        }
        int version = buf.getInt();
        if (version != ROMFS_VERSION) {
            throw new IllegalArgumentException("Unsupported romfs version: " + version);
        }
        long fileCountLong = Integer.toUnsignedLong(buf.getInt());
        buf.getInt(); // reserved

        if (fileCountLong > 1_000_000L) {
            throw new IllegalArgumentException("Invalid romfs image: file count too large.");
        }
        int fileCount = (int) fileCountLong;
        long tableEnd = (long) ROMFS_HEADER_SIZE + (long) fileCount * ROMFS_ENTRY_SIZE;
        if (tableEnd > romfsBytes.length) {
            throw new IllegalArgumentException("Invalid romfs image: truncated file table.");
        }

        List<RomfsEntry> entries = new ArrayList<>(Math.min(fileCount, 128));
        int totalDataBytes = 0;
        for (int i = 0; i < fileCount; i++) {
            long nameOffset = Integer.toUnsignedLong(buf.getInt());
            long nameLen = Integer.toUnsignedLong(buf.getInt());
            long dataOffset = Integer.toUnsignedLong(buf.getInt());
            long dataSize = Integer.toUnsignedLong(buf.getInt());

            if (nameOffset < tableEnd || nameOffset + nameLen > romfsBytes.length) {
                throw new IllegalArgumentException("Invalid romfs entry: name bounds out of range.");
            }
            if (dataOffset < tableEnd || dataOffset + dataSize > romfsBytes.length) {
                throw new IllegalArgumentException("Invalid romfs entry: data bounds out of range.");
            }
            String path = new String(romfsBytes, (int) nameOffset, (int) nameLen, StandardCharsets.UTF_8);
            entries.add(new RomfsEntry(path, (int) dataOffset, (int) dataSize));
            totalDataBytes += (int) dataSize;
        }
        return new RomfsSummary(fileCount, totalDataBytes, entries);
    }

    public static RomfsSummary parseRomfsSummarySafe(byte[] romfsBytes) {
        if (romfsBytes == null || romfsBytes.length == 0) {
            return RomfsSummary.EMPTY;
        }
        try {
            return validateRomfs(romfsBytes);
        } catch (RuntimeException ignored) {
            return RomfsSummary.EMPTY;
        }
    }

    public static RomfsSummary inspectRomfs(byte[] romfsBytes) {
        return parseRomfsSummarySafe(romfsBytes);
    }

    private static Map<String, byte[]> parseExefs(byte[] exefsBytes) {
        if (exefsBytes.length < 12) {
            throw new IllegalArgumentException("Invalid exefs section: truncated header.");
        }
        ByteBuffer buf = ByteBuffer.wrap(exefsBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (byte b : EXEFS_MAGIC) {
            if (buf.get() != b) {
                throw new IllegalArgumentException("Invalid exefs section: missing EXFS magic.");
            }
        }
        int version = Short.toUnsignedInt(buf.getShort());
        if (version != EXEFS_VERSION) {
            throw new IllegalArgumentException("Unsupported exefs version: " + version);
        }
        buf.getShort(); // flags
        long countLong = Integer.toUnsignedLong(buf.getInt());
        if (countLong <= 0 || countLong > 65535L) {
            throw new IllegalArgumentException("Invalid exefs entry count: " + countLong);
        }
        int count = (int) countLong;

        record RawExefsEntry(String path, int flags, long offset, long size) {}
        List<RawExefsEntry> rawEntries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String path = normalizeFsPath(readUtf8Short(buf, "exefs path"));
            if (buf.remaining() < 10) {
                throw new IllegalArgumentException("Invalid exefs entry table: truncated entry.");
            }
            int entryFlags = Short.toUnsignedInt(buf.getShort());
            long dataOffset = Integer.toUnsignedLong(buf.getInt());
            long dataSize = Integer.toUnsignedLong(buf.getInt());
            rawEntries.add(new RawExefsEntry(path, entryFlags, dataOffset, dataSize));
        }

        int dataBase = buf.position();
        Map<String, byte[]> files = new LinkedHashMap<>();
        for (RawExefsEntry raw : rawEntries) {
            if (raw.offset() < dataBase || raw.offset() + raw.size() > exefsBytes.length) {
                throw new IllegalArgumentException("Invalid exefs entry '" + raw.path() + "': bounds out of range.");
            }
            byte[] payload = Arrays.copyOfRange(exefsBytes, (int) raw.offset(), (int) (raw.offset() + raw.size()));
            if (files.put(raw.path(), payload) != null) {
                throw new IllegalArgumentException("Duplicate exefs entry '" + raw.path() + "'.");
            }
        }
        return files;
    }

    private static byte[] encodeMetadataSection(
            String name,
            String title,
            String appVersion,
            String author,
            ScProjectFile.ParsedProject mainProgram
    ) {
        String cleanTitle = title == null ? "" : title.trim();
        String cleanVersion = appVersion == null ? "" : appVersion.trim();
        String cleanAuthor = author == null ? "" : author.trim();
        String cleanTarget = mainProgram.target() == null ? "" : mainProgram.target().trim();
        String cleanArch = mainProgram.archName() == null || mainProgram.archName().isBlank()
                ? "N2" : mainProgram.archName().trim();

        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        byte[] titleBytes = cleanTitle.getBytes(StandardCharsets.UTF_8);
        byte[] versionBytes = cleanVersion.getBytes(StandardCharsets.UTF_8);
        byte[] authorBytes = cleanAuthor.getBytes(StandardCharsets.UTF_8);
        byte[] targetBytes = cleanTarget.getBytes(StandardCharsets.UTF_8);
        byte[] archBytes = cleanArch.getBytes(StandardCharsets.UTF_8);

        Set<Integer> reqIds = new LinkedHashSet<>();
        for (String op : mainProgram.requiredInstructions()) {
            Integer id = BinaryBytecode.OPCODE_MAP.get(op.trim().toUpperCase(Locale.ROOT));
            if (id != null) {
                reqIds.add(id);
            }
        }

        int total = 8
                + 2 + nameBytes.length
                + 2 + titleBytes.length
                + 2 + versionBytes.length
                + 2 + authorBytes.length
                + 2 + targetBytes.length
                + 2 + archBytes.length
                + 2 + reqIds.size() * 2;

        ByteBuffer buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) METADATA_VERSION);
        buf.putShort((short) 0);
        buf.putInt(mainProgram.getInstructionCount());

        putUtf8Short(buf, nameBytes);
        putUtf8Short(buf, titleBytes);
        putUtf8Short(buf, versionBytes);
        putUtf8Short(buf, authorBytes);
        putUtf8Short(buf, targetBytes);
        putUtf8Short(buf, archBytes);

        buf.putShort((short) reqIds.size());
        for (int id : reqIds) {
            buf.putShort((short) id);
        }
        return buf.array();
    }

    private static PackageMetadata parseMetadataSection(
            byte[] metaBytes,
            String fallbackName,
            ScProjectFile.ParsedProject mainProgram
    ) {
        if (metaBytes.length < 22) {
            throw new IllegalArgumentException("Invalid .scp metadata section: truncated header.");
        }
        ByteBuffer buf = ByteBuffer.wrap(metaBytes).order(ByteOrder.LITTLE_ENDIAN);
        int metaVersion = Short.toUnsignedInt(buf.getShort());
        if (metaVersion != METADATA_VERSION) {
            throw new IllegalArgumentException("Unsupported .scp metadata version: " + metaVersion);
        }
        buf.getShort(); // meta flags
        int instrCount = buf.getInt();

        String rawName = readUtf8Short(buf, "name");
        String title = readUtf8Short(buf, "title").trim();
        String appVersion = readUtf8Short(buf, "version").trim();
        String author = readUtf8Short(buf, "author").trim();
        String target = readUtf8Short(buf, "target").trim();
        String arch = readUtf8Short(buf, "arch").trim();

        if (buf.remaining() < 2) {
            throw new IllegalArgumentException("Invalid .scp metadata section: missing required instruction table.");
        }
        int reqCount = Short.toUnsignedInt(buf.getShort());
        if ((long) reqCount * 2L > buf.remaining()) {
            throw new IllegalArgumentException("Invalid .scp metadata section: truncated required instruction table.");
        }
        Set<String> reqSet = new LinkedHashSet<>(reqCount);
        for (int i = 0; i < reqCount; i++) {
            int opcodeId = Short.toUnsignedInt(buf.getShort());
            String opName = BinaryBytecode.getOpcodeName(opcodeId);
            if (opName == null) {
                throw new IllegalArgumentException("Invalid .scp metadata section: unknown opcode ID " + opcodeId + ".");
            }
            reqSet.add(opName);
        }
        reqSet.addAll(mainProgram.requiredInstructions());

        String finalName = normalizePackageName(
                (fallbackName != null && !fallbackName.isBlank()) ? fallbackName : rawName
        );
        if (arch.isEmpty()) {
            arch = mainProgram.archName();
        }
        if (target.isEmpty()) {
            target = mainProgram.target();
        }
        if (instrCount <= 0) {
            instrCount = mainProgram.getInstructionCount();
        }

        return new PackageMetadata(
                finalName,
                title,
                appVersion,
                author,
                target,
                arch,
                instrCount,
                List.copyOf(reqSet)
        );
    }

    private static SectionEntry findSection(List<SectionEntry> sections, int id) {
        for (SectionEntry entry : sections) {
            if (entry.id() == id) {
                return entry;
            }
        }
        return null;
    }

    private static void putUtf8Short(ByteBuffer buf, byte[] bytes) {
        if (bytes.length > 0xFFFF) {
            throw new IllegalArgumentException("Metadata string exceeds 65535 bytes.");
        }
        buf.putShort((short) bytes.length);
        buf.put(bytes);
    }

    private static String readUtf8Short(ByteBuffer buf, String fieldName) {
        if (buf.remaining() < 2) {
            throw new IllegalArgumentException("Invalid .scp file: truncated " + fieldName + " length.");
        }
        int len = Short.toUnsignedInt(buf.getShort());
        if (len > buf.remaining()) {
            throw new IllegalArgumentException("Invalid .scp file: truncated " + fieldName + " data.");
        }
        byte[] bytes = new byte[len];
        buf.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    public static String normalizePackageName(String candidate) {
        String name = candidate == null ? "" : candidate.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1).trim();
        }
        if (name.isEmpty()) {
            name = "package.scp";
        }
        if (!name.toLowerCase(Locale.ROOT).endsWith(".scp")) {
            if (name.toLowerCase(Locale.ROOT).endsWith(".sc")) {
                name = name.substring(0, name.length() - 3);
            }
            name = name + ".scp";
        }
        if (name.length() > MAX_NAME_LENGTH) {
            name = name.substring(0, MAX_NAME_LENGTH - 4) + ".scp";
        }
        return name;
    }

    public static String normalizeFsPath(String rawPath) {
        if (rawPath == null) {
            throw new IllegalArgumentException("Filesystem entry path cannot be null.");
        }
        String unified = rawPath.replace('\\', '/').trim();
        while (unified.startsWith("/")) {
            unified = unified.substring(1);
        }
        List<String> parts = new ArrayList<>();
        for (String seg : unified.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) {
                continue;
            }
            if (seg.equals("..")) {
                throw new IllegalArgumentException("Filesystem entry path cannot contain '..': " + rawPath);
            }
            parts.add(seg);
        }
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("Filesystem entry path cannot be empty: " + rawPath);
        }
        return String.join("/", parts);
    }

    private static byte[] unwrapPackageBytes(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            throw new IllegalArgumentException("Empty .scp file.");
        }
        if (ScProjectFile.isGzip(rawBytes)) {
            return gunzipBounded(rawBytes, PayloadCompression.MAX_UNCOMPRESSED_BYTES);
        }
        if (rawBytes.length > PayloadCompression.MAX_UNCOMPRESSED_BYTES) {
            throw new IllegalArgumentException(".scp file exceeds maximum supported size.");
        }
        return rawBytes;
    }

    private static byte[] gunzipPrefix(byte[] compressed, int maxBytes) {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] buf = new byte[maxBytes];
            int total = 0;
            while (total < maxBytes) {
                int read = gzip.read(buf, total, maxBytes - total);
                if (read < 0) {
                    break;
                }
                total += read;
            }
            return Arrays.copyOf(buf, total);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid compressed .scp file: " + e.getMessage(), e);
        }
    }

    private static byte[] gunzipBounded(byte[] compressed, int maxBytes) {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed));
             ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(compressed.length * 4, 65536))) {
            byte[] buf = new byte[16 * 1024];
            int total = 0;
            int read;
            while ((read = gzip.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IllegalArgumentException("Decompressed .scp file exceeds limit (" + (maxBytes / (1024 * 1024)) + " MB).");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid compressed .scp file: " + e.getMessage(), e);
        }
    }
}
