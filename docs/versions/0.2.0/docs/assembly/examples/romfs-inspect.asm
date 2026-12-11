; Inspect attached RMFS v1 package header and size using RomFS hardware opcodes.
; Bundle an .scp package with: scpack romfs-inspect.asm --romfs assets/ -o romfs-inspect.scp

    RSIZE A
    OUT "RomFS size (bytes): ", 0
    OUT A
    CMP A, 16
    JL no_romfs

    ; Verify 'RMFS' magic bytes at offsets 0..3
    RREAD B, 0
    CMP B, 82 ; 'R'
    JNZ invalid_magic
    RREAD B, 1
    CMP B, 77 ; 'M'
    JNZ invalid_magic
    RREAD B, 2
    CMP B, 70 ; 'F'
    JNZ invalid_magic
    RREAD B, 3
    CMP B, 83 ; 'S'
    JNZ invalid_magic

    ; Copy first 16-byte header into RAM[0x1000..0x100F]
    RBLKR 0x1000, 0, 16
    ; Little-endian fileCount is stored at header bytes 8..11
    MOV A, [0x1008]
    MOV B, [0x1009]
    SHL B, 8
    OR A, B
    OUT "RomFS files: ", 0
    OUT A
    HLT

no_romfs:
    OUT "No RomFS attached."
    HLT

invalid_magic:
    OUT "Invalid RMFS header."
    HLT
