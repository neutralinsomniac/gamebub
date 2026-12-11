package nes

import chisel3._
import chisel3.util._
import lib.mem.MemoryInterface

object NesRomLoader {
  /** Raw uploaded ROM staging base in SDRAM (12 MiB: 0x040_0000..0x0FF_FFFF). */
  val StagingBase = 0x040_0000L
  /** NES PRG-ROM, CHR-ROM, and Mapper 413 extra-ROM destination bases in SDRAM. */
  val PrgDestBase = 0x000_0000L
  val ChrDestBase = 0x020_0000L
  val ExtraDestBase = 0x100_0000L
  /** Optional FDS BIOS staging base in SDRAM (8 KiB: 0x03B_0000..0x03B_1FFF). */
  val FdsBiosStageBase = 0x03B_0000L
  /** FDS BIOS destination in NES SDRAM map (0x000_0000..0x000_1FFF). */
  val FdsBiosDestBase = 0x000_0000L
  val FdsBiosSize = 0x2000
  /** NES CPU-RAM (2 KiB at 0x380000) and CHR-VRAM (2 KiB at 0x3A0000). */
  val CpuRamBase = 0x038_0000L
  val CpuRamSize = 0x800 // 2 KiB
  val VramBase = 0x03A_0000L
  val VramSize = 0x800 // 2 KiB
  /** CARTRAM / FDS disk / EEPROM transfer base in SDRAM (256 KiB at 0x3C0000..0x3FFFFF). */
  val CartRamBase = 0x03C_0000L
  val CartRamSize = 0x4_0000 // 256 KiB
  val EepromSize = 0x800 // 2 KiB

  /** Little-endian 32-bit magic values at offset 0 of uploaded ROM. */
  val MagicNes = 0x1A53454EL // "NES\x1A"
  val MagicNsf = 0x4D53454EL // "NESM"

  object Op extends ChiselEnum {
    val none, loadRom, copyFdsBios, loadEeprom, saveEeprom = Value
  }
}

/**
 * Hardware loader that bridges Game Bub's memory-mapped file uploads to the
 * MiSTer NES `GameLoader` and EEPROM BRAM:
 *
 *  - `loadRom`: clears NES RAM/VRAM/CARTRAM (`0x380000..0x3FFFFF`), inspects
 *    the first 4 bytes of the uploaded file at `0x040_0000` to auto-detect
 *    `.nes`, `.nsf`, or `.fds`, resets `GameLoader`, and streams every byte
 *    from SDRAM through `GameLoader` into the NES SDRAM layout (plus copies
 *    `fds_bios.bin` from `0x03B_0000` to `0x000_0000` if FDS & BIOS loaded).
 *  - `copyFdsBios`: copies `0x03B_0000 -> 0x000_0000` (8 KiB) when `fds_bios.bin`
 *    arrives after an `.fds` file.
 *  - `loadEeprom` / `saveEeprom`: copies 2 KiB between SDRAM `0x03C_0000` and
 *    the core's `eeprom` BRAM for Mapper 16/159 games.
 */
class NesRomLoader extends Module {
  import NesRomLoader._

  val io = IO(new Bundle {
    val start = Input(Bool())
    val op = Input(Op())
    val romSize = Input(UInt(25.W))
    val biosLoaded = Input(Bool())
    val busy = Output(Bool())
    val error = Output(Bool())
    val isFds = Output(Bool())
    val isNsf = Output(Bool())
    val maxDiskside = Output(UInt(2.W))

    /** 32-bit SDRAM port (NesMemory.streamer). */
    val mem = Flipped(new MemoryInterface(addressWidth = 25, dataWidth = 32))
    /** Bulk clk4x SDRAM DMA port (NesMemory.dma) for fast CARTRAM clear, BIOS copy, and .nes PRG/CHR/Extra copy. */
    val dma = Flipped(new NesMemory.DmaPort)

    /** GameLoader pins on `nes_gamebub`. */
    val loaderReset = Output(Bool())
    val loaderDownloading = Output(Bool())
    val loaderFiletype = Output(UInt(4.W))
    val loaderIndata = Output(UInt(8.W))
    val loaderIndataClk = Output(Bool())
    val loaderMemAddr = Input(UInt(25.W))
    val loaderMemWrite = Input(Bool())
    val loaderDone = Input(Bool())
    val loaderError = Input(Bool())
    val loaderPrgSize = Input(UInt(22.W))
    val loaderChrSize = Input(UInt(22.W))
    val loaderExtraSize = Input(UInt(25.W))
    /** High while ch0 SDRAM write is still busy (paces GameLoader bytes). */
    val ch0Busy = Input(Bool())

    /** EEPROM BRAM port B on `nes_gamebub`. */
    val eepromAddr = Output(UInt(11.W))
    val eepromDin = Output(UInt(8.W))
    val eepromWren = Output(Bool())
    val eepromDout = Input(UInt(8.W))
  })

  object State extends ChiselEnum {
    val idle,
      clearCpuRam,
      clearVram,
      clearCartRam,
      readMagic,
      resetLoader,
      fetchWord,
      feedByte,
      waitWrite,
      waitLoaderDone,
      dmaPrg,
      dmaChr,
      dmaExtra,
      dmaBios,
      eepromLoadRead,
      eepromLoadWrite,
      eepromSaveRead,
      eepromSaveWait,
      eepromSaveWrite = Value
  }

  val state = RegInit(State.idle)
  val offset = Reg(UInt(25.W))
  val remaining = Reg(UInt(25.W))
  val bodySrc = Reg(UInt(25.W))
  val bodyRem = Reg(UInt(25.W))
  val wordBuf = Reg(UInt(32.W))
  val byteIdx = Reg(UInt(2.W))
  val resetCnt = Reg(UInt(3.W))
  val filetype = RegInit(0.U(4.W))
  val isNesReg = RegInit(false.B)
  val isFdsReg = RegInit(false.B)
  val isNsfReg = RegInit(false.B)
  val errorReg = RegInit(false.B)
  val maxDisksideReg = RegInit(3.U(2.W))
  val copyBiosAfter = RegInit(false.B)

  io.busy := state =/= State.idle
  io.error := errorReg
  io.isFds := isFdsReg
  io.isNsf := isNsfReg
  io.maxDiskside := maxDisksideReg

  io.mem.enable := false.B
  io.mem.write := false.B
  io.mem.address := 0.U
  io.mem.dataWrite := 0.U
  io.mem.writeStrobe := "b1111".U

  io.dma.enable := false.B
  io.dma.clear := false.B
  io.dma.srcAddr := 0.U
  io.dma.dstAddr := 0.U
  io.dma.wordCount := 0.U

  io.loaderReset := state === State.resetLoader
  io.loaderDownloading := state === State.fetchWord || state === State.feedByte || state === State.waitWrite
  io.loaderFiletype := filetype
  io.loaderIndata := wordBuf.asTypeOf(Vec(4, UInt(8.W)))(byteIdx)
  io.loaderIndataClk := state === State.feedByte

  io.eepromAddr := 0.U
  io.eepromDin := 0.U
  io.eepromWren := false.B

  // Track highest FDS disk side written (matches NES.sv line 1253)
  when (io.loaderDownloading && io.loaderMemWrite && isFdsReg) {
    maxDisksideReg := io.loaderMemAddr(17, 16)
  }

  switch (state) {
    is (State.idle) {
      when (io.start) {
        switch (io.op) {
          is (Op.loadRom) {
            errorReg := false.B
            offset := 0.U
            remaining := io.romSize
            copyBiosAfter := io.biosLoaded
            maxDisksideReg := 3.U
            state := State.clearCpuRam
          }
          is (Op.copyFdsBios) {
            state := State.dmaBios
          }
          is (Op.loadEeprom) {
            offset := 0.U
            state := State.eepromLoadRead
          }
          is (Op.saveEeprom) {
            offset := 0.U
            byteIdx := 0.U
            state := State.eepromSaveRead
          }
        }
      }
    }

    // Clear 2 KiB CPU-RAM (0x380000) and 2 KiB CHR-VRAM (0x3A0000) in 32-bit words (~0.14 ms total)
    is (State.clearCpuRam) {
      io.mem.enable := true.B
      io.mem.write := true.B
      io.mem.address := CpuRamBase.U(25.W) + offset
      io.mem.dataWrite := 0.U
      when (io.mem.done) {
        when (offset === (CpuRamSize - 4).U) {
          offset := 0.U
          state := State.clearVram
        } .otherwise {
          offset := offset + 4.U
        }
      }
    }

    is (State.clearVram) {
      io.mem.enable := true.B
      io.mem.write := true.B
      io.mem.address := VramBase.U(25.W) + offset
      io.mem.dataWrite := 0.U
      when (io.mem.done) {
        when (offset === (VramSize - 4).U) {
          offset := 0.U
          state := State.clearCartRam
        } .otherwise {
          offset := offset + 4.U
        }
      }
    }

    // Clear 256 KiB CARTRAM / FDS disk region (0x3C0000..0x3FFFFF) via burst DMA (~1.7 ms)
    // before GameLoader writes an FDS disk image (and before any .sav overlays it).
    is (State.clearCartRam) {
      io.dma.enable := true.B
      io.dma.clear := true.B
      io.dma.dstAddr := CartRamBase.U(25.W)
      io.dma.wordCount := (CartRamSize / 4).U(23.W)
      when (io.dma.done) {
        state := State.readMagic
      }
    }

    // Read first 4 bytes of uploaded ROM to detect .nes / .nsf / .fds.
    // For .nes files, only the 16-byte iNES/NES 2.0 header is fed to GameLoader
    // (for header validation, mapper_flags, and PRG/CHR/Extra sizes); the ROM
    // body is then copied at ~74 MiB/s by the clk4x burst DMA engine.
    is (State.readMagic) {
      io.mem.enable := true.B
      io.mem.write := false.B
      io.mem.address := StagingBase.U(25.W)
      when (io.mem.done) {
        val m = io.mem.dataRead
        val nes = m === MagicNes.U(32.W)
        val nsf = m === MagicNsf.U(32.W)
        val fds = !nes && !nsf
        filetype := Cat(nsf, fds, nes, false.B)
        isNesReg := nes
        isFdsReg := fds
        isNsfReg := nsf
        resetCnt := 0.U
        offset := 0.U
        when (nes) {
          when (remaining < 16.U) {
            errorReg := true.B
            state := State.idle
          } .otherwise {
            bodySrc := (StagingBase + 16).U(25.W)
            bodyRem := remaining - 16.U
            remaining := 16.U
            state := State.resetLoader
          }
        } .otherwise {
          state := State.resetLoader
        }
      }
    }

    is (State.resetLoader) {
      resetCnt := resetCnt + 1.U
      when (resetCnt === 3.U) {
        state := Mux(remaining === 0.U, State.waitLoaderDone, State.fetchWord)
      }
    }

    is (State.fetchWord) {
      io.mem.enable := true.B
      io.mem.write := false.B
      io.mem.address := StagingBase.U(25.W) + offset
      when (io.mem.done) {
        wordBuf := io.mem.dataRead
        byteIdx := 0.U
        state := State.feedByte
      }
    }

    // One-cycle indata_clk pulse to GameLoader
    is (State.feedByte) {
      state := State.waitWrite
    }

    // One idle clk1x cycle (indata_clk = 0 so NesMemory resets ch0 oldWr) plus
    // wait for SdramEngine to accept the write (typically already done within
    // the feedByte cycle -> ~2.6 clk1x cycles/byte = ~8.2 MiB/s).
    is (State.waitWrite) {
      when (!io.ch0Busy) {
        val nextRem = remaining - 1.U
        remaining := nextRem
        when (nextRem === 0.U) {
          state := State.waitLoaderDone
        } .elsewhen (byteIdx === 3.U) {
          offset := offset + 4.U
          state := State.fetchWord
        } .otherwise {
          byteIdx := byteIdx + 1.U
          state := State.feedByte
        }
      }
    }

    is (State.waitLoaderDone) {
      when (io.loaderDone) {
        errorReg := io.loaderError
        when (io.loaderError) {
          state := State.idle
        } .elsewhen (isNesReg) {
          state := State.dmaPrg
        } .elsewhen (isFdsReg && copyBiosAfter) {
          state := State.dmaBios
        } .otherwise {
          state := State.idle
        }
      }
    }

    // Bulk-copy .nes PRG-ROM (0x000_0000), CHR-ROM (0x020_0000), and Mapper 413
    // extra ROM (0x100_0000) directly via the clk4x burst DMA engine.
    is (State.dmaPrg) {
      val bytes = Cat(0.U(3.W), io.loaderPrgSize).min(bodyRem)
      when (bytes === 0.U) {
        state := State.dmaChr
      } .otherwise {
        io.dma.enable := true.B
        io.dma.clear := false.B
        io.dma.srcAddr := bodySrc
        io.dma.dstAddr := PrgDestBase.U(25.W)
        io.dma.wordCount := (bytes + 3.U)(24, 2)
        when (io.dma.done) {
          bodySrc := bodySrc + bytes
          bodyRem := bodyRem - bytes
          state := State.dmaChr
        }
      }
    }

    is (State.dmaChr) {
      val bytes = Cat(0.U(3.W), io.loaderChrSize).min(bodyRem)
      when (bytes === 0.U) {
        state := State.dmaExtra
      } .otherwise {
        io.dma.enable := true.B
        io.dma.clear := false.B
        io.dma.srcAddr := bodySrc
        io.dma.dstAddr := ChrDestBase.U(25.W)
        io.dma.wordCount := (bytes + 3.U)(24, 2)
        when (io.dma.done) {
          bodySrc := bodySrc + bytes
          bodyRem := bodyRem - bytes
          state := State.dmaExtra
        }
      }
    }

    is (State.dmaExtra) {
      val bytes = io.loaderExtraSize.min(bodyRem)
      when (bytes === 0.U) {
        state := State.idle
      } .otherwise {
        io.dma.enable := true.B
        io.dma.clear := false.B
        io.dma.srcAddr := bodySrc
        io.dma.dstAddr := ExtraDestBase.U(25.W)
        io.dma.wordCount := (bytes + 3.U)(24, 2)
        when (io.dma.done) {
          state := State.idle
        }
      }
    }

    // Copy 8 KiB FDS BIOS from SDRAM 0x03B_0000 to SDRAM 0x000_0000 via burst DMA
    is (State.dmaBios) {
      io.dma.enable := true.B
      io.dma.clear := false.B
      io.dma.srcAddr := FdsBiosStageBase.U(25.W)
      io.dma.dstAddr := FdsBiosDestBase.U(25.W)
      io.dma.wordCount := (FdsBiosSize / 4).U(23.W)
      when (io.dma.done) {
        state := State.idle
      }
    }

    // Copy 2 KiB EEPROM from SDRAM 0x03C_0000 to eeprom BRAM
    is (State.eepromLoadRead) {
      io.mem.enable := true.B
      io.mem.write := false.B
      io.mem.address := CartRamBase.U(25.W) + offset
      when (io.mem.done) {
        wordBuf := io.mem.dataRead
        byteIdx := 0.U
        state := State.eepromLoadWrite
      }
    }

    is (State.eepromLoadWrite) {
      io.eepromAddr := offset(10, 0) + byteIdx
      io.eepromDin := wordBuf.asTypeOf(Vec(4, UInt(8.W)))(byteIdx)
      io.eepromWren := true.B
      when (byteIdx === 3.U) {
        when (offset === (EepromSize - 4).U) {
          state := State.idle
        } .otherwise {
          offset := offset + 4.U
          state := State.eepromLoadRead
        }
      } .otherwise {
        byteIdx := byteIdx + 1.U
      }
    }

    // Copy 2 KiB EEPROM from eeprom BRAM to SDRAM 0x03C_0000
    is (State.eepromSaveRead) {
      io.eepromAddr := offset(10, 0) + byteIdx
      state := State.eepromSaveWait
    }

    is (State.eepromSaveWait) {
      io.eepromAddr := offset(10, 0) + byteIdx
      val bytes = Wire(Vec(4, UInt(8.W)))
      bytes := wordBuf.asTypeOf(Vec(4, UInt(8.W)))
      bytes(byteIdx) := io.eepromDout
      wordBuf := bytes.asUInt
      when (byteIdx === 3.U) {
        state := State.eepromSaveWrite
      } .otherwise {
        byteIdx := byteIdx + 1.U
        state := State.eepromSaveRead
      }
    }

    is (State.eepromSaveWrite) {
      io.mem.enable := true.B
      io.mem.write := true.B
      io.mem.address := CartRamBase.U(25.W) + offset
      io.mem.dataWrite := wordBuf
      when (io.mem.done) {
        when (offset === (EepromSize - 4).U) {
          state := State.idle
        } .otherwise {
          offset := offset + 4.U
          byteIdx := 0.U
          state := State.eepromSaveRead
        }
      }
    }
  }
}
