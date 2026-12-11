package nes

import chisel3._
import chisel3.simulator.EphemeralSimulator._
import org.scalatest.freespec.AnyFreeSpec
import psx.{SdramChipsModel, SdramEngine}

import scala.collection.mutable
import scala.util.Random

/**
 * Verifies NesMemory (host 32-bit port, ch0/ch1/ch2 8-bit channels with
 * coherent 32-bit read caches, and 64-bit savestate port) against the
 * cycle-accurate SdramChipsModel at 4:1 clk4x:clk1x ratio.
 */
class NesMemorySpec extends AnyFreeSpec {
  val Clock4xHz = 85.909091e6
  val config = SdramEngine.Config(
    clockHz = Clock4xHz,
    chips = 1,
    captureLatency = 4, // SdramChipsModel delivers beat 0 at n+2 (captureLatency 4)
    sourceBits = NesMemory.SourceBits,
    tInit = 2000,
    ioPrimitives = false,
  )

  /** Harness generating phase-aligned 4:1 clk4x and clk1x from a single 2x base clock. */
  class Harness extends Module {
    val io = IO(new Bundle {
      val hostEn = Input(Bool())
      val hostWr = Input(Bool())
      val hostAddr = Input(UInt(25.W))
      val hostWdata = Input(UInt(32.W))
      val hostRdata = Output(UInt(32.W))
      val hostDone = Output(Bool())

      val stEn = Input(Bool())
      val stWr = Input(Bool())
      val stAddr = Input(UInt(25.W))
      val stWdata = Input(UInt(32.W))
      val stRdata = Output(UInt(32.W))
      val stDone = Output(Bool())

      val dmaEn = Input(Bool())
      val dmaClear = Input(Bool())
      val dmaSrc = Input(UInt(25.W))
      val dmaDst = Input(UInt(25.W))
      val dmaWords = Input(UInt(23.W))
      val dmaDone = Output(Bool())

      val ch0Addr = Input(UInt(25.W))
      val ch0Rd = Input(Bool())
      val ch0Wr = Input(Bool())
      val ch0Din = Input(UInt(8.W))
      val ch0Dout = Output(UInt(8.W))
      val ch0Busy = Output(Bool())
      val ch0Pending = Output(Bool())

      val ch1Addr = Input(UInt(25.W))
      val ch1Rd = Input(Bool())
      val ch1Wr = Input(Bool())
      val ch1Din = Input(UInt(8.W))
      val ch1Dout = Output(UInt(8.W))
      val ch1Busy = Output(Bool())

      val ssEna = Input(Bool())
      val ssRnw = Input(Bool())
      val ssAdr = Input(UInt(26.W))
      val ssDin = Input(UInt(64.W))
      val ssBe = Input(UInt(8.W))
      val ssDout = Output(UInt(64.W))
      val ssDone = Output(Bool())

      val ssLatchIn = Input(UInt(16.W))
      val ssLatchLoad = Input(Bool())
      val ssLatchOut = Output(UInt(16.W))

      val pins = new SdramEngine.Pins(1)
      val ready = Output(Bool())
      val clk1xEdge = Output(Bool())
      val clk4xEdge = Output(Bool())
    })

    // Free-running 3-bit divider on base clock (2x clk4x):
    // bit 0 = clk4x, bit 2 = clk1x (exact 4:1 ratio, shared delta on rising edges)
    val div = withReset(false.B) {
      val c = RegInit(0.U(3.W))
      c := c + 1.U
      c
    }
    val clk4x = div(0).asClock
    val clk1x = div(2).asClock
    io.clk4xEdge := div(0) === 0.U
    io.clk1xEdge := div === 0.U

    val mem = withClockAndReset(clk4x, reset) { Module(new NesMemory(config)) }
    mem.io.clk1x := clk1x
    mem.io.reset1x := reset.asBool
    mem.io.cacheInvalidate := false.B

    mem.io.host.enable := io.hostEn
    mem.io.host.write := io.hostWr
    mem.io.host.address := io.hostAddr
    mem.io.host.dataWrite := io.hostWdata
    mem.io.host.writeStrobe := "b1111".U
    io.hostRdata := mem.io.host.dataRead
    io.hostDone := mem.io.host.done

    mem.io.streamer.enable := io.stEn
    mem.io.streamer.write := io.stWr
    mem.io.streamer.address := io.stAddr
    mem.io.streamer.dataWrite := io.stWdata
    mem.io.streamer.writeStrobe := "b1111".U
    io.stRdata := mem.io.streamer.dataRead
    io.stDone := mem.io.streamer.done

    mem.io.dma.enable := io.dmaEn
    mem.io.dma.clear := io.dmaClear
    mem.io.dma.srcAddr := io.dmaSrc
    mem.io.dma.dstAddr := io.dmaDst
    mem.io.dma.wordCount := io.dmaWords
    io.dmaDone := mem.io.dma.done

    mem.io.ch0.addr := io.ch0Addr
    mem.io.ch0.rd := io.ch0Rd
    mem.io.ch0.wr := io.ch0Wr
    mem.io.ch0.din := io.ch0Din
    io.ch0Dout := mem.io.ch0.dout
    io.ch0Busy := mem.io.ch0.busy
    io.ch0Pending := mem.io.ch0Pending

    mem.io.ch1.addr := io.ch1Addr
    mem.io.ch1.rd := io.ch1Rd
    mem.io.ch1.wr := io.ch1Wr
    mem.io.ch1.din := io.ch1Din
    io.ch1Dout := mem.io.ch1.dout
    io.ch1Busy := mem.io.ch1.busy

    mem.io.ch2.addr := 0.U
    mem.io.ch2.rd := false.B
    mem.io.ch2.wr := false.B
    mem.io.ch2.din := 0.U

    mem.io.saveState.ena := io.ssEna
    mem.io.saveState.rnw := io.ssRnw
    mem.io.saveState.adr := io.ssAdr
    mem.io.saveState.din := io.ssDin
    mem.io.saveState.be := io.ssBe
    io.ssDout := mem.io.saveState.dout
    io.ssDone := mem.io.saveState.done

    mem.io.ssIn := io.ssLatchIn
    mem.io.ssLoad := io.ssLatchLoad
    io.ssLatchOut := mem.io.ssOut

    io.pins <> mem.io.pins
    io.ready := mem.io.ready
  }

  "host, byte channels with cache coherence, and 64-bit savestate port round-trip cleanly" in {
    val model = new SdramChipsModel(config, 1)
    simulate(new Harness) { dut =>
      var clk4xCycle = 0L
      var inReset = true

      def stepBase(): Unit = {
        if (!inReset && dut.io.clk4xEdge.peek().litToBoolean) {
          val dqIn = model.cycle(clk4xCycle,
            dut.io.pins.csN.peek().litValue.toInt,
            dut.io.pins.rasN.peek().litValue.toInt,
            dut.io.pins.casN.peek().litValue.toInt,
            dut.io.pins.weN.peek().litValue.toInt,
            dut.io.pins.bank.peek().litValue.toInt,
            dut.io.pins.address.peek().litValue.toInt,
            dut.io.pins.dqm.peek().litValue.toInt,
            dut.io.pins.dqOut.peek().litValue.toInt,
            dut.io.pins.dqOe.peek().litValue.toInt)
          dut.io.pins.dqIn.poke(dqIn.U)
          clk4xCycle += 1
        }
        dut.clock.step()
      }

      def step1x(): Unit = {
        do { stepBase() } while (!dut.io.clk1xEdge.peek().litToBoolean)
      }

      dut.reset.poke(true.B)
      for (_ <- 0 until 4) step1x()
      dut.reset.poke(false.B)
      inReset = false

      var timeout = 0
      while (!dut.io.ready.peek().litToBoolean && timeout < 5000) {
        step1x()
        timeout += 1
      }
      assert(dut.io.ready.peek().litToBoolean, "SDRAM did not initialize")

      // 1. Host 32-bit writes & reads
      val shadow = mutable.Map[Int, Int]()
      def hostWrite(addr: Int, data: Long): Unit = {
        dut.io.hostEn.poke(true.B)
        dut.io.hostWr.poke(true.B)
        dut.io.hostAddr.poke(addr.U)
        dut.io.hostWdata.poke(data.U)
        var t = 0
        while (!dut.io.hostDone.peek().litToBoolean && t < 100) { step1x(); t += 1 }
        assert(dut.io.hostDone.peek().litToBoolean, f"hostWrite timeout at 0x$addr%x")
        dut.io.hostEn.poke(false.B)
        step1x()
        for (b <- 0 until 4) shadow(addr + b) = ((data >> (8 * b)) & 0xFF).toInt
      }
      def hostRead(addr: Int): Long = {
        dut.io.hostEn.poke(true.B)
        dut.io.hostWr.poke(false.B)
        dut.io.hostAddr.poke(addr.U)
        var t = 0
        while (!dut.io.hostDone.peek().litToBoolean && t < 100) { step1x(); t += 1 }
        assert(dut.io.hostDone.peek().litToBoolean, f"hostRead timeout at 0x$addr%x")
        val v = dut.io.hostRdata.peek().litValue.toLong
        dut.io.hostEn.poke(false.B)
        step1x()
        v
      }

      hostWrite(0x000000, 0xDEADBEEFL)
      hostWrite(0x000004, 0x12345678L)
      hostWrite(0x200000, 0xCAFEBABEL)
      assert(hostRead(0x000000) == 0xDEADBEEFL)
      assert(hostRead(0x000004) == 0x12345678L)
      assert(hostRead(0x200000) == 0xCAFEBABEL)

      // 2. Ch0 (PPU) sequential byte reads (miss then 3 cache hits)
      def ch0Read(addr: Int): Int = {
        dut.io.ch0Addr.poke(addr.U)
        dut.io.ch0Rd.poke(true.B)
        step1x()
        var t = 0
        while (dut.io.ch0Busy.peek().litToBoolean && t < 50) { step1x(); t += 1 }
        assert(!dut.io.ch0Busy.peek().litToBoolean)
        val v = dut.io.ch0Dout.peek().litValue.toInt
        dut.io.ch0Rd.poke(false.B)
        step1x()
        v
      }
      def ch0Write(addr: Int, data: Int): Unit = {
        dut.io.ch0Addr.poke(addr.U)
        dut.io.ch0Din.poke(data.U)
        dut.io.ch0Wr.poke(true.B)
        step1x()
        var t = 0
        while (dut.io.ch0Busy.peek().litToBoolean && t < 50) { step1x(); t += 1 }
        assert(!dut.io.ch0Busy.peek().litToBoolean)
        dut.io.ch0Wr.poke(false.B)
        step1x()
        shadow(addr) = data & 0xFF
      }
      def ch1Write(addr: Int, data: Int): Unit = {
        dut.io.ch1Addr.poke(addr.U)
        dut.io.ch1Din.poke(data.U)
        dut.io.ch1Wr.poke(true.B)
        step1x()
        var t = 0
        while (dut.io.ch1Busy.peek().litToBoolean && t < 50) { step1x(); t += 1 }
        assert(!dut.io.ch1Busy.peek().litToBoolean)
        dut.io.ch1Wr.poke(false.B)
        step1x()
        shadow(addr) = data & 0xFF
      }
      def ch1Read(addr: Int): Int = {
        dut.io.ch1Addr.poke(addr.U)
        dut.io.ch1Rd.poke(true.B)
        step1x()
        var t = 0
        while (dut.io.ch1Busy.peek().litToBoolean && t < 50) { step1x(); t += 1 }
        assert(!dut.io.ch1Busy.peek().litToBoolean)
        val v = dut.io.ch1Dout.peek().litValue.toInt
        dut.io.ch1Rd.poke(false.B)
        step1x()
        v
      }

      assert(ch0Read(0x200000) == 0xBE)
      assert(ch0Read(0x200001) == 0xBA)
      assert(ch0Read(0x200002) == 0xFE)
      assert(ch0Read(0x200003) == 0xCA)

      // 3. Cross-channel cache coherence: ch1 writes to 0x200001, ch0 must see new byte!
      ch1Write(0x200001, 0x42)
      assert(ch0Read(0x200001) == 0x42, "ch0 cache did not invalidate on ch1 write!")
      assert(ch1Read(0x000000) == 0xEF)
      assert(ch1Read(0x000003) == 0xDE)

      // 4. Savestate 64-bit write & read in slot 2 (DWORD addr 0x0380_0000 + 2 * 0x80000 = 0x0390_0000 -> SDRAM 0x1C0_0000)
      def ssWrite(dwordAdr: Int, data: BigInt, be: Int = 0xFF): Unit = {
        dut.io.ssAdr.poke(dwordAdr.U)
        dut.io.ssDin.poke(data.U)
        dut.io.ssBe.poke(be.U)
        dut.io.ssRnw.poke(false.B)
        dut.io.ssEna.poke(true.B)
        step1x()
        dut.io.ssEna.poke(false.B)
        var t = 0
        while (!dut.io.ssDone.peek().litToBoolean && t < 100) { step1x(); t += 1 }
        assert(dut.io.ssDone.peek().litToBoolean, "ssWrite timeout")
        step1x()
      }
      def ssRead(dwordAdr: Int): BigInt = {
        dut.io.ssAdr.poke(dwordAdr.U)
        dut.io.ssRnw.poke(true.B)
        dut.io.ssEna.poke(true.B)
        step1x()
        dut.io.ssEna.poke(false.B)
        var t = 0
        while (!dut.io.ssDone.peek().litToBoolean && t < 100) { step1x(); t += 1 }
        assert(dut.io.ssDone.peek().litToBoolean, "ssRead timeout")
        val v = dut.io.ssDout.peek().litValue
        step1x()
        v
      }

      val ssPattern = (BigInt(0x00051000L) << 32) | BigInt(0x00000007L)
      ssWrite(0x03900000, ssPattern)
      assert(ssRead(0x03900000) == ssPattern)
      // Verify host sees the exact same 64-bit word at SDRAM 0x1C0_0000
      assert(hostRead(0x1C00000) == 0x00000007L)
      assert(hostRead(0x1C00004) == 0x00051000L)

      // 5. Savestate ch0/ch1 latch save/restore
      dut.io.ssLatchIn.poke(0xA55A.U)
      dut.io.ssLatchLoad.poke(true.B)
      step1x()
      dut.io.ssLatchLoad.poke(false.B)
      step1x()
      assert(dut.io.ssLatchOut.peek().litValue == 0xA55A)
      assert(dut.io.ch0Dout.peek().litValue == 0x5A)
      assert(dut.io.ch1Dout.peek().litValue == 0xA5)

      // 6. Local BRAM: 2 KiB CPU-RAM (0x380000) and 2 KiB PPU-VRAM (0x3A0000)
      // Verify 32-bit host <-> 8-bit ch0/ch1 coherence and byte-write masking.
      hostWrite(0x380000, 0x11223344L)
      hostWrite(0x3A0000, 0x55667788L)
      assert(ch1Read(0x380000) == 0x44)
      assert(ch1Read(0x380003) == 0x11)
      assert(ch0Read(0x3A0000) == 0x88)
      assert(ch0Read(0x3A0003) == 0x55)
      ch1Write(0x380001, 0xAA)
      ch0Write(0x3A0002, 0xBB)
      assert(hostRead(0x380000) == 0x1122AA44L)
      assert(hostRead(0x3A0000) == 0x55BB7788L)

      // 7. Random byte traffic across ch0/ch1 (SDRAM CARTRAM + local BRAM)
      val rng = new Random(42)
      for (_ <- 0 until 200) {
        val base = rng.nextInt(3) match {
          case 0 => 0x3C0000
          case 1 => 0x380000
          case _ => 0x3A0000
        }
        val addr = base + rng.nextInt(64)
        if (rng.nextBoolean()) {
          val d = rng.nextInt(256)
          if (base == 0x3A0000) ch0Write(addr, d) else ch1Write(addr, d)
        } else if (shadow.contains(addr)) {
          val got = if (rng.nextBoolean()) ch0Read(addr) else ch1Read(addr)
          assert(got == shadow(addr), f"mismatch at 0x$addr%x: got 0x$got%x, expected 0x${shadow(addr)}%x")
        }
      }

      // 8. Realistic active-scanline PPU + CPU traffic: verify near-zero stalls
      // even when CHR pattern fetches force SDRAM row conflicts.
      hostWrite(0x000000, 0x04030201L)
      hostWrite(0x000004, 0x08070605L)
      hostWrite(0x200000, 0x14131211L) // Bank 2, row A
      hostWrite(0x200008, 0x18171615L) // Bank 2, row A (+8 = MSB plane)
      hostWrite(0x200800, 0x24232221L) // Bank 2, row B (conflicts with row A!)
      hostWrite(0x200808, 0x28272625L) // Bank 2, row B (+8 = MSB plane)
      hostWrite(0x380010, 0x34333231L) // CPU zero-page RAM (BRAM)
      hostWrite(0x3A0000, 0x44434241L) // PPU nametable (BRAM)
      hostWrite(0x3A03C0, 0x54535251L) // PPU attribute table (BRAM)

      var totalCycles = 0
      var stallCycles = 0
      var ppuPhase = 0 // 0..7 clk1x cycles per PPU fetch (rd high during 0..3, sampled at edge 4)
      var ppuFetch = 0 // 0=NT, 1=AT, 2=CHR_LSB, 3=CHR_MSB
      var tileFlip = false
      var cpuPhase = 0 // 0..11 clk1x cycles per CPU cycle (rd high during 5..9, sampled at edge 10)
      var cpuStep = 0
      var ppuActive = false
      var cpuActive = false
      var ppuExpected = 0
      var cpuExpected = 0

      for (_ <- 0 until 2400) {
        // Drive PPU / CPU request lines for the current clk1x cycle
        if (ppuPhase == 0 && !ppuActive) {
          val addr = ppuFetch match {
            case 0 => 0x3A0000
            case 1 => 0x3A03C0
            case 2 => if (tileFlip) 0x200800 else 0x200000
            case _ => if (tileFlip) 0x200808 else 0x200008
          }
          ppuExpected = shadow(addr)
          dut.io.ch0Addr.poke(addr.U)
          dut.io.ch0Rd.poke(true.B)
          ppuActive = true
          if (ppuFetch == 3) tileFlip = !tileFlip
          ppuFetch = (ppuFetch + 1) % 4
        } else if (ppuPhase == 4) {
          dut.io.ch0Rd.poke(false.B)
        }

        if (cpuPhase == 5 && !cpuActive) {
          val addr = (cpuStep % 5) match {
            case 0 => 0x000000
            case 1 => 0x000001
            case 2 => 0x380010 // zero-page BRAM read in middle of PRG fetch stream
            case 3 => 0x000002
            case _ => 0x000004
          }
          cpuExpected = shadow(addr)
          dut.io.ch1Addr.poke(addr.U)
          dut.io.ch1Rd.poke(true.B)
          cpuActive = true
          cpuStep += 1
        } else if (cpuPhase == 10) {
          dut.io.ch1Rd.poke(false.B)
        }

        // Advance one clk1x cycle (4 clk4x cycles), then check BUFGCE stall at the rising edge
        step1x()
        totalCycles += 1

        val ppuCe = ppuPhase == 3 || ppuPhase == 7
        val cartCe = cpuPhase == 9
        val cpuCe = cpuPhase == 11
        val stall = (dut.io.ch0Busy.peek().litToBoolean && ppuCe) ||
          (dut.io.ch1Busy.peek().litToBoolean && (cartCe || cpuCe))

        if (stall) {
          stallCycles += 1
        } else {
          if (ppuPhase == 3 && ppuActive) {
            val got = dut.io.ch0Dout.peek().litValue.toInt
            assert(got == ppuExpected, f"PPU read mismatch at cycle $totalCycles: got 0x$got%x, expected 0x$ppuExpected%x")
            ppuActive = false
          }
          if (cpuPhase == 9 && cpuActive) {
            val got = dut.io.ch1Dout.peek().litValue.toInt
            assert(got == cpuExpected, f"CPU read mismatch at cycle $totalCycles: got 0x$got%x, expected 0x$cpuExpected%x")
            cpuActive = false
          }
          ppuPhase = (ppuPhase + 1) % 8
          cpuPhase = (cpuPhase + 1) % 12
        }
      }
      dut.io.ch0Rd.poke(false.B)
      dut.io.ch1Rd.poke(false.B)
      step1x()
      val stallPct = 100.0 * stallCycles / totalCycles
      assert(stallPct < 1.0, f"Unexpectedly high NES stall rate: $stallCycles/$totalCycles ($stallPct%.2f%%)")

      // 9. Exact NesRomLoader patterns under concurrent Host verify_file reads:
      // (a) Streamer biosRead/biosWrite copy across a 1 KiB row boundary (0x3B03F0 -> 0x0003F0, 64 bytes)
      // (b) Streamer fetchWord (0x400000+) -> 4x ch0 byte writes (0x3C0010+) with concurrent Host reads
      for (i <- 0 until 16) {
        val pat = 0xA5000000L | (i.toLong << 16) | (0x5A00L + i)
        hostWrite(0x3B03F0 + i * 4, pat)
        hostWrite(0x0003F0 + i * 4, 0L)
      }
      // Exact NesRomLoader biosRead -> biosWrite FSM (0 idle cycles between states)
      for (i <- 0 until 16) {
        dut.io.stEn.poke(true.B)
        dut.io.stWr.poke(false.B)
        dut.io.stAddr.poke((0x3B03F0 + i * 4).U)
        dut.io.stWdata.poke(0.U)
        while ({ step1x(); !dut.io.stDone.peek().litToBoolean }) {}
        val word = dut.io.stRdata.peek().litValue.toLong
        dut.io.stWr.poke(true.B)
        dut.io.stAddr.poke((0x0003F0 + i * 4).U)
        dut.io.stWdata.poke(word.U)
        while ({ step1x(); !dut.io.stDone.peek().litToBoolean }) {}
      }
      dut.io.stEn.poke(false.B)
      dut.io.stWr.poke(false.B)
      step1x()
      for (i <- 0 until 16) {
        val expected = 0xA5000000L | (i.toLong << 16) | (0x5A00L + i)
        val got = hostRead(0x0003F0 + i * 4)
        assert(got == expected, f"BIOS copy corrupted at word $i (0x${0x0003F0 + i * 4}%x): got 0x$got%08x, expected 0x$expected%08x")
      }

      // (b) Exact NesRomLoader fetchWord -> 4x ch0 writes to 0x3C0010+ with concurrent Host reads
      val fdsBytes = (0 until 64).map(i => (0x01 + i * 7) & 0xFF)
      for (w <- 0 until 16) {
        val word = fdsBytes(w * 4).toLong | (fdsBytes(w * 4 + 1).toLong << 8) |
          (fdsBytes(w * 4 + 2).toLong << 16) | (fdsBytes(w * 4 + 3).toLong << 24)
        hostWrite(0x400010 + w * 4, word & 0xFFFFFFFFL)
        hostWrite(0x3C0010 + w * 4, 0L)
      }
      var hostToggle = 0
      def tickWithHost(): Unit = {
        // Interleave Host verify_file reads to Bank 0 (0x400800) every few cycles
        if (hostToggle % 5 == 0) {
          dut.io.hostEn.poke(true.B)
          dut.io.hostWr.poke(false.B)
          dut.io.hostAddr.poke(0x400800.U)
        } else if (dut.io.hostDone.peek().litToBoolean) {
          dut.io.hostEn.poke(false.B)
        }
        hostToggle += 1
        step1x()
      }
      for (w <- 0 until 16) {
        dut.io.stEn.poke(true.B)
        dut.io.stWr.poke(false.B)
        dut.io.stAddr.poke((0x400010 + w * 4).U)
        while ({ tickWithHost(); !dut.io.stDone.peek().litToBoolean }) {}
        val word = dut.io.stRdata.peek().litValue.toLong
        dut.io.stEn.poke(false.B)
        for (b <- 0 until 4) {
          val byteVal = ((word >> (b * 8)) & 0xFFL).toInt
          val dstAddr = 0x3C0010 + w * 4 + b
          dut.io.ch0Addr.poke(dstAddr.U)
          dut.io.ch0Din.poke(byteVal.U)
          dut.io.ch0Wr.poke(true.B)
          tickWithHost() // feedByte
          dut.io.ch0Wr.poke(false.B)
          var t = 0
          do {
            tickWithHost() // waitWrite
            t += 1
          } while (dut.io.ch0Pending.peek().litToBoolean && t < 50)
          assert(!dut.io.ch0Pending.peek().litToBoolean)
        }
      }
      dut.io.hostEn.poke(false.B)
      step1x()
      val gotFds = (0 until 64).map(i => ch1Read(0x3C0010 + i))
      assert(
        gotFds == fdsBytes,
        s"FDS bytes corrupted in SDRAM: first mismatch at idx ${gotFds.zip(fdsBytes).indexWhere { case (a, b) => a != b }} " +
          s"got=${gotFds.take(16).map(x => f"$x%02x").mkString(" ")} " +
          s"expected=${fdsBytes.take(16).map(x => f"$x%02x").mkString(" ")}",
      )

      // 10. Bulk clk4x DMA clear & copy (Action 52 2 MiB ROM path):
      // (a) DMA clear across multiple 1 KiB rows (0x3C0000..0x3C07FF = 2 KiB = 512 words)
      val clearWords = 512
      for (w <- 0 until clearWords) {
        hostWrite(0x3C0000 + w * 4, 0xCAFE0000L | w)
      }
      val clearStart4x = clk4xCycle
      dut.io.dmaEn.poke(true.B)
      dut.io.dmaClear.poke(true.B)
      dut.io.dmaSrc.poke(0.U)
      dut.io.dmaDst.poke(0x3C0000.U)
      dut.io.dmaWords.poke(clearWords.U)
      var dmaTicks = 0
      while ({ step1x(); dmaTicks += 1; !dut.io.dmaDone.peek().litToBoolean && dmaTicks < 5000 }) {}
      assert(dut.io.dmaDone.peek().litToBoolean, "DMA clear timed out")
      val clearCycles4x = clk4xCycle - clearStart4x
      dut.io.dmaEn.poke(false.B)
      step1x()
      for (w <- 0 until clearWords) {
        val got = hostRead(0x3C0000 + w * 4)
        assert(got == 0L, f"DMA clear failed at word $w: got 0x$got%08x")
      }
      val clear256kMs = (clearCycles4x.toDouble / (clearWords * 4)) * (256 * 1024) / Clock4xHz * 1000.0
      info(f"DMA clear: $clearCycles4x clk4x cycles for ${clearWords * 4} B -> projected 256 KiB = $clear256kMs%.2f ms")
      assert(clear256kMs < 5.0, f"DMA 256 KiB CARTRAM clear too slow: projected $clear256kMs%.2f ms")

      // (b) DMA copy from +16 staging offset across multiple 1 KiB rows & chunks
      //     (0x400010 -> 0x000000, 645 words = 2580 bytes, non-multiple of 64 words)
      //     with concurrent Host verify_file reads to verify both correctness and
      //     that Host read latency stays well inside the 16 MHz QSPI dummy budget.
      val copyWords = 645
      val copySrc = 0x400010
      val copyDst = 0x000000
      for (w <- 0 until copyWords) {
        val pat = ((0x13579BDFL ^ (w.toLong * 0x01010101L)) & 0xFFFFFFFFL)
        hostWrite(copySrc + w * 4, pat)
        hostWrite(copyDst + w * 4, 0L)
      }
      // Measure uncontended copy speed first (Action 52 = 2 MiB must be well under 100 ms)
      val copyStart4x = clk4xCycle
      dut.io.dmaEn.poke(true.B)
      dut.io.dmaClear.poke(false.B)
      dut.io.dmaSrc.poke(copySrc.U)
      dut.io.dmaDst.poke(copyDst.U)
      dut.io.dmaWords.poke(copyWords.U)
      dmaTicks = 0
      while ({ step1x(); dmaTicks += 1; !dut.io.dmaDone.peek().litToBoolean && dmaTicks < 10000 }) {}
      assert(dut.io.dmaDone.peek().litToBoolean, "DMA copy timed out")
      val copyCycles4x = clk4xCycle - copyStart4x
      dut.io.dmaEn.poke(false.B)
      step1x()
      for (w <- 0 until copyWords) {
        val expected = ((0x13579BDFL ^ (w.toLong * 0x01010101L)) & 0xFFFFFFFFL)
        val got = hostRead(copyDst + w * 4)
        assert(got == expected, f"DMA copy mismatch at word $w: got 0x$got%08x, expected 0x$expected%08x")
      }
      val copy2MiBMs = (copyCycles4x.toDouble / (copyWords * 4)) * (2 * 1024 * 1024) / Clock4xHz * 1000.0
      info(f"DMA copy: $copyCycles4x clk4x cycles for ${copyWords * 4} B -> projected 2 MiB (Action 52) = $copy2MiBMs%.2f ms")
      assert(copy2MiBMs < 40.0, f"DMA 2 MiB copy too slow for 100 ms SETUP_TIMEOUT: projected $copy2MiBMs%.2f ms")

      // (c) DMA copy under concurrent Host verify_file reads (every ~12 clk1x cycles)
      //     -> copy to CHR region 0x200000 and assert worst-case Host read latency < 55 clk4x cycles (~640 ns)
      val chrDst = 0x200000
      for (w <- 0 until 260) {
        hostWrite(chrDst + w * 4, 0L)
      }
      dut.io.dmaEn.poke(true.B)
      dut.io.dmaClear.poke(false.B)
      dut.io.dmaSrc.poke(copySrc.U)
      dut.io.dmaDst.poke(chrDst.U)
      dut.io.dmaWords.poke(260.U)
      var hostBusy = false
      var hostReqStart4x = 0L
      var maxHostLat4x = 0L
      var hostPollIdx = 0
      dmaTicks = 0
      while ({
        if (!hostBusy && (dmaTicks % 12 == 0)) {
          val hAddr = copySrc + (hostPollIdx % 260) * 4
          dut.io.hostEn.poke(true.B)
          dut.io.hostWr.poke(false.B)
          dut.io.hostAddr.poke(hAddr.U)
          hostBusy = true
          hostReqStart4x = clk4xCycle
        }
        step1x()
        if (hostBusy && dut.io.hostDone.peek().litToBoolean) {
          val lat = clk4xCycle - hostReqStart4x
          if (lat > maxHostLat4x) maxHostLat4x = lat
          val expected = ((0x13579BDFL ^ ((hostPollIdx % 260).toLong * 0x01010101L)) & 0xFFFFFFFFL)
          val got = dut.io.hostRdata.peek().litValue.toLong
          assert(got == expected, f"Host verify read corrupted during DMA at idx $hostPollIdx: got 0x$got%08x, expected 0x$expected%08x")
          dut.io.hostEn.poke(false.B)
          hostBusy = false
          hostPollIdx += 1
        }
        dmaTicks += 1
        !dut.io.dmaDone.peek().litToBoolean && dmaTicks < 10000
      }) {}
      assert(dut.io.dmaDone.peek().litToBoolean, "DMA copy under Host contention timed out")
      dut.io.dmaEn.poke(false.B)
      // Drain any in-flight Host verify read before starting read-back checks
      while (hostBusy) {
        step1x()
        if (dut.io.hostDone.peek().litToBoolean) {
          val lat = clk4xCycle - hostReqStart4x
          if (lat > maxHostLat4x) maxHostLat4x = lat
          dut.io.hostEn.poke(false.B)
          hostBusy = false
        }
      }
      step1x()
      info(f"DMA copy under Host verify contention: max Host read latency = $maxHostLat4x clk4x cycles (${maxHostLat4x / Clock4xHz * 1e9}%.0f ns)")
      assert(maxHostLat4x < 55, s"Host read latency during DMA too high for 16 MHz QSPI dummy budget: $maxHostLat4x clk4x cycles")
      for (w <- 0 until 260) {
        val expected = ((0x13579BDFL ^ (w.toLong * 0x01010101L)) & 0xFFFFFFFFL)
        val got = hostRead(chrDst + w * 4)
        assert(got == expected, f"DMA CHR copy under contention mismatch at word $w: got 0x$got%08x, expected 0x$expected%08x")
      }
      assert(model.errors.isEmpty, model.errors.mkString("\n"))
    }
  }
}
