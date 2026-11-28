; ============================================
; Program: romfs-game.asm
; Description: Inspects romfs assets, builds a 3D scene + 2D entity,
;              draws bitmap HUD text, and presents with GFRAME
; ============================================

    OUT "Probing embedded romfs..."
    RFSCOUNT A
    OUT "romfs file count: ", 0
    OUT A

    CMP A, 0
    JZ no_assets

    ; Copy first entry name into RAM[4096..4159] and print byte size
    RFSNAME B, 4096, 0, 64
    RFSOPEN C, 4096
    RFSSIZE D, C
    OUT "First asset handle: ", 0
    OUT C
    OUT "First asset size (bytes): ", 0
    OUT D

    ; Read first 16 bytes (unpacked) into RAM[4200..]
    RFSREAD B, 4200, C, 0, 16, 0

no_assets:
    ; Configure 3D scene (Three.js-style opcodes)
    G3D A, 7, 0, 1800, 4500            ; CAM_POS (0, 1.8, 4.5)
    G3D A, 8, 0, 0, 0                  ; CAM_LOOKAT (0, 0, 0)
    G3D A, 0, 0, 1200, 1200, 1200, 0xFF33AAFF ; ADD_MESH box
    MOV D, A                           ; D = 3D box ID
    G3D A, 3, D, 20, 35, 0             ; SET_ROT (20, 35, 0)

    ; Configure 2D Kaboom entity
    G2D A, 0, 40, 440, 120, 36, 0xFF22CC88, tag_str
    G2D A, 9, 900                      ; SET_GRAVITY

    ; Render 3D + 2D + bitmap text and flip canvas to display
    GFRAME A, 0, 60                    ; BEGIN(60)
    G3D A, 12, 0xFF101828              ; RENDER 3D
    G2D A, 14, 0                       ; DRAW 2D (0 preserves 3D canvas)
    GFRAME A, 5, 24, 24, hud_str, 0xFFFFFFFF, 2
    GFRAME A, 6                        ; FLIP
    HLT

    ORG 4300
tag_str:
    DB "platform", 0
hud_str:
    DB "ROMFS + 3D/2D ASM ENGINE", 0
