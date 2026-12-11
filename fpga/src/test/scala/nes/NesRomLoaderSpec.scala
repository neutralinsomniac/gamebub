package nes

import chisel3._
import chisel3.simulator.EphemeralSimulator._
import org.scalatest.freespec.AnyFreeSpec

import scala.collection.mutable

/**
 * Verifies NesRomLoader: RAM clear, iNES/NSF/FDS magic auto-detection,
 * GameLoader byte streaming, FDS BIOS copy, and 2 KiB EEPROM load/save.
 */
class NesRomLoaderSpec extends AnyFreeSpec {
  private def runWithMemory(initWords: Map[Long, Long] = Map.empty)(body: (NesRomLoader, mutable.Map[Long, Long], Array[Int]) => Unit): Unit = {
    val sdram = mutable.Map[Long, Long]() ++ initWords
    val eeprom = Array.fill(2048)(0)

    simulate(new NesRomLoader) { dut =>
      dut.reset.poke(true.B)
      dut.io.start.poke(false.B)
      dut.io.op.poke(NesRomLoader.Op.none)
      dut.io.romSize.poke(0.U)
      dut.io.biosLoaded.poke(false.B)
      dut.io.mem.done.poke(false.B)
      dut.io.mem.dataRead.poke(0.U)
      dut.io.dma.done.poke(false.B)
      dut.io.loaderMemAddr.poke(0.U)
      dut.io.loaderMemWrite.poke(false.B)
      dut.io.loaderDone.poke(false.B)
      dut.io.loaderError.poke(false.B)
      dut.io.loaderPrgSize.poke(0.U)
      dut.io.loaderChrSize.poke(0.U)
      dut.io.loaderExtraSize.poke(0.U)
      dut.io.ch0Busy.poke(false.B)
      dut.io.eepromDout.poke(0.U)
      dut.clock.step(2)
      dut.reset.poke(false.B)

      body(dut, sdram, eeprom)
    }
  }

  private def serviceCycle(
    dut: NesRomLoader,
    sdram: mutable.Map[Long, Long],
    eeprom: Array[Int],
    streamed: mutable.ArrayBuffer[Int],
  ): Unit = {
    // 1-cycle memory response
    if (dut.io.mem.enable.peek().litToBoolean) {
      val addr = dut.io.mem.address.peek().litValue.toLong & ~3L
      if (dut.io.mem.write.peek().litToBoolean) {
        sdram(addr) = dut.io.mem.dataWrite.peek().litValue.toLong & 0xFFFFFFFFL
      } else {
        dut.io.mem.dataRead.poke(sdram.getOrElse(addr, 0L).U)
      }
      dut.io.mem.done.poke(true.B)
    } else {
      dut.io.mem.done.poke(false.B)
    }

    // 1-cycle DMA model (mirrors NesMemory.dma enable/done handshake)
    if (dut.io.dma.enable.peek().litToBoolean && !dut.io.dma.done.peek().litToBoolean) {
      val isClear = dut.io.dma.clear.peek().litToBoolean
      val src = dut.io.dma.srcAddr.peek().litValue.toLong & ~3L
      val dst = dut.io.dma.dstAddr.peek().litValue.toLong & ~3L
      val words = dut.io.dma.wordCount.peek().litValue.toInt
      for (w <- 0 until words) {
        val d = dst + w * 4L
        sdram(d) = if (isClear) 0L else sdram.getOrElse(src + w * 4L, 0L)
      }
      dut.io.dma.done.poke(true.B)
    } else {
      dut.io.dma.done.poke(false.B)
    }

    // EEPROM BRAM model (synchronous 1-cycle read, write on rising edge)
    val eAddr = dut.io.eepromAddr.peek().litValue.toInt
    val eWr = dut.io.eepromWren.peek().litToBoolean
    val eDin = dut.io.eepromDin.peek().litValue.toInt

    // Capture GameLoader bytes
    if (dut.io.loaderIndataClk.peek().litToBoolean) {
      streamed += dut.io.loaderIndata.peek().litValue.toInt
    }

    dut.clock.step()
    if (eWr) {
      eeprom(eAddr) = eDin
    }
    dut.io.eepromDout.poke(eeprom(eAddr).U)
  }

  "detects iNES magic, clears RAM, feeds 16-byte header to GameLoader, and DMA-copies PRG/CHR/Extra" in {
    // Action 52 NES 2.0 header (Mapper 228) followed by small PRG + CHR + Extra payload words
    val headerBytes = Seq(
      0x4E, 0x45, 0x53, 0x1A, // "NES\x1A"
      0x60, 0x40, 0x40, 0xE8, // 1.5 MiB PRG, 512 KiB CHR, Mapper 228, NES 2.0
      0x00, 0x00, 0x00, 0x00,
      0x00, 0x00, 0x00, 0x01,
    )
    val prgBytes = Seq(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88) // 8 bytes
    val chrBytes = Seq(0xAA, 0xBB, 0xCC, 0xDD)                         // 4 bytes
    val extraBytes = Seq(0xDE, 0xAD, 0xBE, 0xEF)                       // 4 bytes
    val romBytes = headerBytes ++ prgBytes ++ chrBytes ++ extraBytes

    val init = mutable.Map[Long, Long]()
    // Dirty CPU-RAM, CHR-VRAM, and CARTRAM that must be cleared
    init(NesRomLoader.CpuRamBase) = 0xDEADBEEFL
    init(NesRomLoader.VramBase) = 0x12345678L
    init(NesRomLoader.CartRamBase) = 0xFFFFFFFFL
    init(NesRomLoader.CartRamBase + NesRomLoader.CartRamSize - 4) = 0xCAFEBABEL
    for (i <- romBytes.indices by 4) {
      val w = romBytes(i).toLong | (romBytes(i + 1).toLong << 8) | (romBytes(i + 2).toLong << 16) | (romBytes(i + 3).toLong << 24)
      init(NesRomLoader.StagingBase + i) = w
    }

    runWithMemory(init.toMap) { (dut, sdram, eeprom) =>
      val streamed = mutable.ArrayBuffer[Int]()
      dut.io.start.poke(true.B)
      dut.io.op.poke(NesRomLoader.Op.loadRom)
      dut.io.romSize.poke(romBytes.length.U)
      dut.clock.step()
      dut.io.start.poke(false.B)

      var cycles = 0
      var sawReset = false
      while (dut.io.busy.peek().litToBoolean && cycles < 300000) {
        if (dut.io.loaderReset.peek().litToBoolean) {
          sawReset = true
          assert(dut.io.loaderFiletype.peek().litValue == 2, "expected type_nes (bit 1)")
        }
        // Once the 16-byte header is streamed and downloading drops, GameLoader reports sizes and done
        if (streamed.length == 16 && !dut.io.loaderDownloading.peek().litToBoolean) {
          dut.io.loaderPrgSize.poke(prgBytes.length.U)
          dut.io.loaderChrSize.poke(chrBytes.length.U)
          dut.io.loaderExtraSize.poke(extraBytes.length.U)
          dut.io.loaderDone.poke(true.B)
        }
        serviceCycle(dut, sdram, eeprom, streamed)
        cycles += 1
      }
      assert(!dut.io.busy.peek().litToBoolean, "loader did not finish")
      assert(!dut.io.error.peek().litToBoolean, "unexpected loader error")
      assert(sawReset, "GameLoader was not reset")
      assert(streamed.toSeq == headerBytes, s"expected only 16-byte header streamed to GameLoader, got ${streamed.length} bytes")
      assert(sdram(NesRomLoader.CpuRamBase) == 0L, "CPU-RAM was not cleared")
      assert(sdram(NesRomLoader.VramBase) == 0L, "CHR-VRAM was not cleared")
      assert(sdram(NesRomLoader.CartRamBase) == 0L, "CARTRAM start was not cleared")
      assert(sdram(NesRomLoader.CartRamBase + NesRomLoader.CartRamSize - 4) == 0L, "CARTRAM end was not cleared")
      assert(sdram(NesRomLoader.PrgDestBase) == 0x44332211L, "PRG word 0 mismatch")
      assert(sdram(NesRomLoader.PrgDestBase + 4) == 0x88776655L, "PRG word 1 mismatch")
      assert(sdram(NesRomLoader.ChrDestBase) == 0xDDCCBBAAL, "CHR word 0 mismatch")
      assert(sdram(NesRomLoader.ExtraDestBase) == 0xEFBEADDEL, "Extra word 0 mismatch")
      assert(!dut.io.isFds.peek().litToBoolean)
      assert(!dut.io.isNsf.peek().litToBoolean)
    }
  }

  "detects FDS image, clears CARTRAM before streaming, tracks maxDiskside, and copies BIOS" in {
    val fdsBytes = Seq(
      0x46, 0x44, 0x53, 0x1A, // "FDS\x1A"
      0x02, 0x00, 0x00, 0x00,
      0x00, 0x00, 0x00, 0x00,
      0x00, 0x00, 0x00, 0x00,
      0x01, 0x2A, 0x4E, 0x49, // Block 1 start: 0x01 "*NI"
    )
    val init = mutable.Map[Long, Long]()
    init(NesRomLoader.CartRamBase) = 0xFFFFFFFFL
    init(NesRomLoader.CartRamBase + 0x10) = 0xFFFFFFFFL
    for (i <- fdsBytes.indices by 4) {
      val w = fdsBytes(i).toLong | (fdsBytes(i + 1).toLong << 8) | (fdsBytes(i + 2).toLong << 16) | (fdsBytes(i + 3).toLong << 24)
      init(NesRomLoader.StagingBase + i) = w
    }
    for (i <- 0 until NesRomLoader.FdsBiosSize by 4) {
      init(NesRomLoader.FdsBiosStageBase + i) = 0xB0000000L + i
    }

    runWithMemory(init.toMap) { (dut, sdram, eeprom) =>
      val streamed = mutable.ArrayBuffer[Int]()
      dut.io.biosLoaded.poke(true.B)
      dut.io.start.poke(true.B)
      dut.io.op.poke(NesRomLoader.Op.loadRom)
      dut.io.romSize.poke(fdsBytes.length.U)
      dut.clock.step()
      dut.io.start.poke(false.B)

      var cycles = 0
      var sawReset = false
      while (dut.io.busy.peek().litToBoolean && cycles < 300000) {
        if (dut.io.loaderReset.peek().litToBoolean) {
          sawReset = true
          assert(dut.io.loaderFiletype.peek().litValue == 4, "expected type_fds (bit 2)")
          // CARTRAM must already be cleared before GameLoader receives bytes
          assert(sdram(NesRomLoader.CartRamBase) == 0L)
          assert(sdram(NesRomLoader.CartRamBase + 0x10) == 0L)
        }
        // Simulate GameLoader writing side 1 (0x3D0010 -> bits 17:16 == 1) on the final byte
        if (dut.io.loaderIndataClk.peek().litToBoolean && streamed.length == fdsBytes.length - 1) {
          dut.io.loaderMemAddr.poke(0x03D_0010.U)
          dut.io.loaderMemWrite.poke(true.B)
        } else {
          dut.io.loaderMemWrite.poke(false.B)
        }
        if (streamed.length == fdsBytes.length && !dut.io.loaderDownloading.peek().litToBoolean) {
          dut.io.loaderDone.poke(true.B)
        }
        serviceCycle(dut, sdram, eeprom, streamed)
        cycles += 1
      }
      assert(!dut.io.busy.peek().litToBoolean, "FDS loader did not finish")
      assert(sawReset)
      assert(streamed.toSeq == fdsBytes)
      assert(dut.io.isFds.peek().litToBoolean)
      assert(dut.io.maxDiskside.peek().litValue == 1)
      assert(sdram(NesRomLoader.FdsBiosDestBase) == 0xB0000000L)
      assert(sdram(NesRomLoader.FdsBiosDestBase + 0x1FFC) == 0xB0001FFCL)
    }
  }

  "copies FDS BIOS and round-trips 2 KiB EEPROM" in {
    val init = mutable.Map[Long, Long]()
    for (i <- 0 until NesRomLoader.FdsBiosSize by 4) {
      init(NesRomLoader.FdsBiosStageBase + i) = (0xA0000000L + i)
    }
    for (i <- 0 until NesRomLoader.EepromSize by 4) {
      init(NesRomLoader.CartRamBase + i) = (0x55000000L + i)
    }

    runWithMemory(init.toMap) { (dut, sdram, eeprom) =>
      val streamed = mutable.ArrayBuffer[Int]()

      // 1. Copy FDS BIOS
      dut.io.start.poke(true.B)
      dut.io.op.poke(NesRomLoader.Op.copyFdsBios)
      dut.clock.step()
      dut.io.start.poke(false.B)
      var c = 0
      while (dut.io.busy.peek().litToBoolean && c < 20000) {
        serviceCycle(dut, sdram, eeprom, streamed); c += 1
      }
      assert(!dut.io.busy.peek().litToBoolean)
      assert(sdram(NesRomLoader.FdsBiosDestBase) == 0xA0000000L)
      assert(sdram(NesRomLoader.FdsBiosDestBase + 0x1FFC) == 0xA0001FFCL)

      // 2. Load EEPROM from SDRAM -> BRAM
      dut.io.start.poke(true.B)
      dut.io.op.poke(NesRomLoader.Op.loadEeprom)
      dut.clock.step()
      dut.io.start.poke(false.B)
      c = 0
      while (dut.io.busy.peek().litToBoolean && c < 20000) {
        serviceCycle(dut, sdram, eeprom, streamed); c += 1
      }
      assert(!dut.io.busy.peek().litToBoolean)
      assert(eeprom(0) == 0x00 && eeprom(3) == 0x55)
      assert(eeprom(4) == 0x04 && eeprom(7) == 0x55)

      // Mutate EEPROM and save back to SDRAM
      eeprom(0) = 0x77
      eeprom(1) = 0x88
      eeprom(2) = 0x99
      eeprom(3) = 0xAA
      sdram(NesRomLoader.CartRamBase) = 0L

      dut.io.start.poke(true.B)
      dut.io.op.poke(NesRomLoader.Op.saveEeprom)
      dut.clock.step()
      dut.io.start.poke(false.B)
      c = 0
      while (dut.io.busy.peek().litToBoolean && c < 20000) {
        serviceCycle(dut, sdram, eeprom, streamed); c += 1
      }
      assert(!dut.io.busy.peek().litToBoolean)
      assert(sdram(NesRomLoader.CartRamBase) == 0xAA998877L)
    }
  }
}
