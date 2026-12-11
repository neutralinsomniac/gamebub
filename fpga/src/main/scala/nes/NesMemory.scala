package nes

import chisel3._
import chisel3.util._
import lib.mem.MemoryInterface
import psx.SdramEngine

object NesMemory {
  object Source {
    val Host = 0
    val Ch0 = 1      // PPU / GameLoader
    val Ch1 = 2      // CPU
    val Ch2 = 3      // Savestate SDRAM RAM copy
    val SaveState = 4 // Savestate 64-bit storage port
    val Streamer = 5  // ROM streamer / EEPROM / RAM clear
    val Dma = 6       // clk4x burst DMA copy/clear engine
  }
  val SourceBits = 3
  val NumSources = 7
  /** 64-word (256-byte) LUT-RAM copy buffer, issued in <= 8-word bursts so Host QSPI reads never underflow. */
  val DmaBufWords = 64
  val DmaMaxBurstWords = 8

  /**
   * 1 KiB rows (512 16-bit columns).
   * Bank bit 1 = address(21) ^ address(20) puts PRG-ROM (0x000000..0x0FFFFF) and
   * CARTRAM/save RAM (0x3C0000..0x3FFFFF) in banks 0-1 and CHR-ROM/RAM
   * (0x200000..0x2FFFFF) in banks 2-3 so CPU fetches and PPU pattern fetches
   * never evict each other's open SDRAM rows. Bank bit 0 = address(10)
   * interleaves consecutive 1 KiB pages across each pair of banks.
   */
  def bank(address: UInt): UInt = Cat(address(21) ^ address(20), address(10))
  def row(address: UInt): UInt = Cat(address(24, 22), address(20, 11))
  def column(address: UInt): UInt = Cat(address(9, 2), 0.U(1.W))

  /** Inverse of bank/row/column -> 23-bit word address = byteAddress(24, 2). */
  def wordAddrFromTxn(txn: SdramEngine.Transaction): UInt = Cat(
    txn.row(12, 10),         // address(24, 22)
    txn.bank(1) ^ txn.row(9), // address(21)
    txn.row(9, 0),           // address(20, 11)
    txn.bank(0),             // address(10)
    txn.column(8, 1),        // address(9, 2)
  )

  /** 2 KiB NES internal CPU RAM (0x380000..0x3807FF), backed by FPGA BRAM. */
  def isCpuRam(address: UInt): Bool = address(24, 11) === (0x380000 >> 11).U(14.W)
  /** 2 KiB NES internal PPU nametable VRAM (0x3A0000..0x3A07FF), backed by FPGA BRAM. */
  def isPpuVram(address: UInt): Bool = address(24, 11) === (0x3A0000 >> 11).U(14.W)
  def isLocalRam(address: UInt): Bool = isCpuRam(address) || isPpuVram(address)

  /** Single 8-bit channel matching MiSTer NES sdram.sv semantics (edge-triggered rd/wr). */
  class ByteChannel extends Bundle {
    val addr = Input(UInt(25.W))
    val rd = Input(Bool())
    val wr = Input(Bool())
    val din = Input(UInt(8.W))
    val dout = Output(UInt(8.W))
    val busy = Output(Bool())
  }

  /** 64-bit savestate storage channel matching MiSTer NES SAVE_out_*. */
  class SaveStatePort extends Bundle {
    val din = Input(UInt(64.W))
    val dout = Output(UInt(64.W))
    val adr = Input(UInt(26.W))
    val rnw = Input(Bool())
    val ena = Input(Bool())
    val be = Input(UInt(8.W))
    val done = Output(Bool())
  }

  /** Bulk SDRAM DMA copy/clear port (clk1x handshake, runs in 8-word bursts at clk4x). */
  class DmaPort extends Bundle {
    val enable = Input(Bool())
    val clear = Input(Bool())
    val srcAddr = Input(UInt(25.W))
    val dstAddr = Input(UInt(25.W))
    val wordCount = Input(UInt(23.W))
    val done = Output(Bool())
  }

  /** Base byte address in SDRAM of the 4 x 2 MiB save-state slots (8 MiB total, 0x180_0000..0x1FF_FFFF). */
  val SaveStateBase = 0x180_0000L
}

/**
 * Single-chip 32 MiB SDRAM memory subsystem for the MiSTer NES core,
 * running at `clk4x` (85.909 MHz, phase-aligned 4:1 with `clk1x` 21.477 MHz).
 *
 * Uses [[psx.SdramEngine]] (IOB-registered pins, open-page bank tracking) so
 * single-word reads complete in 5 `clk4x` cycles on a row hit and 9 on a row
 * miss (~1.25 to 2.25 NES master clocks). Each 8-bit channel (PPU, CPU,
 * savestate RAM) also keeps a coherent 32-bit last-word read cache so
 * sequential byte reads hit in 0 SDRAM cycles.
 *
 * Priority order (highest first): Host (SPI reads have tight dummy-cycle
 * budgets), Ch0 (PPU/loader), Ch1 (CPU), Ch2 (savestate RAM), SaveState
 * (64-bit DDR port), Streamer (setup-only ROM/BIOS/clear engine).
 */
class NesMemory(config: SdramEngine.Config) extends Module {
  import NesMemory._
  require(config.chips == 1)
  require(config.sourceBits == SourceBits)

  val io = IO(new Bundle {
    val clk1x = Input(Clock())
    val reset1x = Input(Bool())

    val host = new MemoryInterface(addressWidth = 25, dataWidth = 32)
    val ch0 = new ByteChannel
    /** True while a Ch0 SDRAM request is waiting to be accepted by SdramEngine (used to pace GameLoader writes). */
    val ch0Pending = Output(Bool())
    val ch1 = new ByteChannel
    val ch2 = new ByteChannel
    val saveState = new SaveStatePort
    val streamer = new MemoryInterface(addressWidth = 25, dataWidth = 32)
    val dma = new DmaPort

    /** Invalidate all channel read caches (e.g. during host transfers or reset). */
    val cacheInvalidate = Input(Bool())

    /** Savestate latch save/restore for ch0_dout (bits 7:0) and ch1_dout (bits 15:8). */
    val ssIn = Input(UInt(16.W))
    val ssLoad = Input(Bool())
    val ssOut = Output(UInt(16.W))

    val pins = new SdramEngine.Pins(1)
    val ready = Output(Bool())
    val rowHit = Output(Bool())
    val rowConflict = Output(Bool())
  })

  val engine = Module(new SdramEngine(config))
  io.pins <> engine.io.pins
  io.ready := engine.io.ready
  io.rowHit := engine.io.rowHit
  io.rowConflict := engine.io.rowConflict

  //////////////////////////////////
  // clk1x phase detection (4:1 ratio)
  //////////////////////////////////
  val toggle1x = withClockAndReset(io.clk1x, io.reset1x) {
    val t = RegInit(false.B)
    t := !t
    t
  }
  val toggle4x = RegNext(toggle1x, false.B)
  val toggle4xPrev = RegNext(toggle4x, false.B)
  /** High on the first clk4x cycle after clk1x registers update. */
  val first = toggle4x =/= toggle4xPrev

  //////////////////////////////////
  // Arbiter
  //////////////////////////////////
  class Offer extends Bundle {
    val valid = Bool()
    val txn = new SdramEngine.Transaction(SourceBits)
  }
  def txnFor(address: UInt, words: UInt, write: Bool, source: Int): SdramEngine.Transaction = {
    val t = Wire(new SdramEngine.Transaction(SourceBits))
    t.chip := 0.U
    t.bank := NesMemory.bank(address)
    t.row := NesMemory.row(address)
    t.column := NesMemory.column(address)
    t.words := words
    t.write := write
    t.source := source.U
    t
  }
  val offers = Wire(Vec(NumSources, new Offer))
  val priority = Seq(Source.Host, Source.Ch0, Source.Ch1, Source.Ch2, Source.SaveState, Source.Streamer, Source.Dma)
  val chosen = PriorityMux(priority.map(s => (offers(s).valid, s.U(SourceBits.W))) :+ (true.B, 0.U(SourceBits.W)))
  engine.io.request.valid := offers.map(_.valid).reduce(_ || _)
  engine.io.request.bits := offers(chosen).txn
  def accepted(source: Int): Bool = engine.io.request.ready && engine.io.request.valid && chosen === source.U

  val writeData = Wire(Vec(NumSources, UInt(32.W)))
  val writeMask = Wire(Vec(NumSources, UInt(4.W)))
  writeData := DontCare
  writeMask := DontCare
  engine.io.writeData := writeData(engine.io.writeSource)
  engine.io.writeMask := writeMask(engine.io.writeSource)

  val read = engine.io.read
  def readFor(source: Int): Bool = read.valid && read.bits.source === source.U

  //////////////////////////////////
  // Local BRAM for 2 KiB CPU-RAM (0x380000) & 2 KiB PPU-VRAM (0x3A0000)
  //////////////////////////////////
  // Backing the NES's two tiny internal RAMs in separate RAMB18s removes 100%
  // of CPU zero-page/stack/work-RAM traffic and 50% of PPU active-scanline
  // traffic (nametables + attributes) from SDRAM, eliminating bank thrashing
  // and keeping ch1's 4-byte PRG-ROM cache hot across RAM accesses.
  class BramOffer extends Bundle {
    val valid = Bool()
    val word = UInt(9.W)
    val write = Bool()
    val data = UInt(32.W)
    val mask = UInt(4.W)
  }
  val bramPriority = Seq(Source.Host, Source.Ch0, Source.Ch1, Source.Ch2, Source.Streamer)
  val bramOffers = Wire(Vec(2, Vec(6, new BramOffer)))
  for (r <- 0 until 2; s <- 0 until 6) {
    bramOffers(r)(s).valid := false.B
    bramOffers(r)(s).word := 0.U
    bramOffers(r)(s).write := false.B
    bramOffers(r)(s).data := 0.U
    bramOffers(r)(s).mask := 0.U
  }

  val bramAnyValid = Wire(Vec(2, Bool()))
  val bramChosen = Wire(Vec(2, UInt(SourceBits.W)))
  val bramRdValid = Wire(Vec(2, Bool()))
  val bramRdSrc = Wire(Vec(2, UInt(SourceBits.W)))
  val bramRdData = Wire(Vec(2, UInt(32.W)))

  for (r <- 0 until 2) {
    val mem = SyncReadMem(512, Vec(4, UInt(8.W)))
    val anyV = bramOffers(r).map(_.valid).reduce(_ || _)
    val chSrc = PriorityMux(bramPriority.map(s => (bramOffers(r)(s).valid, s.U(SourceBits.W))) :+ (true.B, 0.U(SourceBits.W)))
    val sel = bramOffers(r)(chSrc)
    val doWr = anyV && sel.write
    val doRd = anyV && !sel.write
    when (doWr) {
      mem.write(sel.word, sel.data.asTypeOf(Vec(4, UInt(8.W))), sel.mask.asBools)
    }
    bramAnyValid(r) := anyV
    bramChosen(r) := chSrc
    bramRdValid(r) := RegNext(doRd, false.B)
    bramRdSrc(r) := RegNext(chSrc, 0.U(SourceBits.W))
    bramRdData(r) := mem.read(sel.word, doRd).asUInt
  }

  def bramAccepted(source: Int): Bool =
    (bramAnyValid(0) && bramChosen(0) === source.U) ||
    (bramAnyValid(1) && bramChosen(1) === source.U)
  def anyAccepted(source: Int): Bool = accepted(source) || bramAccepted(source)
  def bramReadFor(source: Int): Bool =
    (bramRdValid(0) && bramRdSrc(0) === source.U) ||
    (bramRdValid(1) && bramRdSrc(1) === source.U)
  def bramReadDataFor(source: Int): UInt =
    Mux(bramRdValid(0) && bramRdSrc(0) === source.U, bramRdData(0), bramRdData(1))
  def anyReadFor(source: Int): Bool = readFor(source) || bramReadFor(source)
  def anyReadData(source: Int): UInt = Mux(bramReadFor(source), bramReadDataFor(source), read.bits.data)

  // Global write snoop for cache coherence across all channels: whenever any
  // SDRAM write is accepted by the engine (or cacheInvalidate/DMA is active),
  // invalidate matching/all channel 32-bit last-word caches.
  val dmaActive = Wire(Bool())
  val snoopInvalidateAllReg = RegInit(true.B)
  when (first) {
    snoopInvalidateAllReg := io.cacheInvalidate
  }
  val snoopInvalidateAll = snoopInvalidateAllReg || dmaActive
  val snoopWriteValid = engine.io.request.ready && engine.io.request.valid && engine.io.request.bits.write
  val snoopWriteWord = wordAddrFromTxn(engine.io.request.bits)

  //////////////////////////////////
  // Helper: 32-bit clk1x MemoryInterface (Host & Streamer)
  //////////////////////////////////
  def wireWordPort(port: MemoryInterface, source: Int): Unit = {
    val active = RegInit(false.B)
    val acceptedReg = RegInit(false.B)
    val doneFlag = RegInit(false.B)
    val reqAddr = Reg(UInt(25.W))
    val reqWrite = Reg(Bool())
    val reqData = Reg(UInt(32.W))
    val reqMask = Reg(UInt(4.W))
    val respData = Reg(UInt(32.W))

    val done1x = withClockAndReset(io.clk1x, io.reset1x) { RegNext(doneFlag, false.B) }
    when (first && done1x) {
      doneFlag := false.B
    }
    port.done := done1x
    port.dataRead := withClock(io.clk1x) { RegEnable(respData, doneFlag && !done1x) }

    when (first && port.enable && !active && !doneFlag && !done1x) {
      active := true.B
      acceptedReg := false.B
      reqAddr := port.address
      reqWrite := port.write
      reqData := port.dataWrite
      reqMask := port.writeStrobe
    }

    val reqValid = active && !acceptedReg
    val reqCpuRam = isCpuRam(reqAddr)
    val reqPpuVram = isPpuVram(reqAddr)
    val reqLocal = reqCpuRam || reqPpuVram

    val o = offers(source)
    o.valid := reqValid && !reqLocal
    o.txn := txnFor(reqAddr, 0.U, reqWrite, source)
    writeData(source) := reqData
    writeMask(source) := reqMask

    for ((r, hit) <- Seq((0, reqCpuRam), (1, reqPpuVram))) {
      bramOffers(r)(source).valid := reqValid && hit
      bramOffers(r)(source).word := reqAddr(10, 2)
      bramOffers(r)(source).write := reqWrite
      bramOffers(r)(source).data := reqData
      bramOffers(r)(source).mask := reqMask
    }

    when (bramAccepted(source)) {
      acceptedReg := true.B
      when (reqWrite) {
        active := false.B
        doneFlag := true.B
      }
    }
    when (accepted(source)) {
      acceptedReg := true.B
    }
    // Wait for SdramEngine to actually sample writeData/writeMask on writeTake
    // before completing an SDRAM write (prevents the next request from clobbering
    // reqData/reqMask during precharge/activate/readToWrite delays).
    when (active && acceptedReg && reqWrite && engine.io.writeTake && engine.io.writeSource === source.U) {
      active := false.B
      doneFlag := true.B
    }
    when (anyReadFor(source)) {
      respData := anyReadData(source)
      active := false.B
      doneFlag := true.B
    }
  }

  wireWordPort(io.host, Source.Host)
  wireWordPort(io.streamer, Source.Streamer)

  //////////////////////////////////
  // Helper: 8-bit NES channel (Ch0 PPU, Ch1 CPU, Ch2 Savestate RAM)
  //////////////////////////////////
  def wireByteChannel(
    ch: ByteChannel,
    source: Int,
    ssRestore: Option[UInt] = None,
    useDout1x: Boolean = true,
  ): (UInt, Bool) = {
    val oldRd = RegInit(false.B)
    val oldWr = RegInit(false.B)
    val pending = RegInit(false.B)
    val inFlightRead = RegInit(false.B)
    val inFlightWrite = RegInit(false.B)
    val reqAddr = Reg(UInt(25.W))
    val reqWrite = Reg(Bool())
    val reqData = Reg(UInt(8.W))
    val inflightWriteData = Reg(UInt(32.W))
    val inflightWriteMask = Reg(UInt(4.W))

    val cacheValid = RegInit(false.B)
    val cacheWord = Reg(UInt(23.W))
    val cacheData = Reg(UInt(32.W))
    val dout = RegInit(0.U(8.W))
    // When `useDout1x` is set (ch1 CPU -> T65 deep combinational path, ch2),
    // register `dout` into the `clk1x` domain and track updates directly via
    // `doutGen =/= doutGen1x` (no extra clk4x ack round-trip). On `ch0` (PPU,
    // tight 4-clk1x window, shallow PPU input logic), drive `dout` directly
    // from the synchronous `clk4x` register so even SDRAM row conflicts finish
    // 3 clk4x cycles before `ppu_ce` with zero stalls.
    val doutGenOpt = if (useDout1x) Some(RegInit(0.U(2.W))) else None
    def bumpDoutGen(): Unit = doutGenOpt.foreach(g => g := g + 1.U)

    when (snoopInvalidateAll) {
      cacheValid := false.B
    } .elsewhen (snoopWriteValid && cacheValid && cacheWord === snoopWriteWord) {
      cacheValid := false.B
    }

    // Edge detect on clk1x-domain rd/wr signals. Hold oldRd/oldWr while signal
    // stays high so a multi-cycle pulse triggers exactly one transaction.
    val rdRise = ch.rd && !oldRd
    val wrRise = ch.wr && !oldWr
    when (first) {
      oldRd := ch.rd
      oldWr := ch.wr
    }

    val start = first && (rdRise || wrRise)
    val isWr = wrRise
    val wordAddr = ch.addr(24, 2)
    val byteIdx = ch.addr(1, 0)
    val localStart = isLocalRam(ch.addr)
    val cacheHit = !isWr && !localStart && cacheValid && cacheWord === wordAddr &&
      !(snoopWriteValid && snoopWriteWord === wordAddr) && !snoopInvalidateAll

    when (start) {
      when (cacheHit) {
        dout := cacheData.asTypeOf(Vec(4, UInt(8.W)))(byteIdx)
        bumpDoutGen()
      } .otherwise {
        pending := true.B
        reqAddr := ch.addr
        reqWrite := isWr
        reqData := ch.din
        when (isWr) {
          // Match sdram.sv: a write also updates dout to the written byte.
          dout := ch.din
          bumpDoutGen()
        }
      }
    }

    val reqCpuRam = isCpuRam(reqAddr)
    val reqPpuVram = isPpuVram(reqAddr)
    val reqLocal = reqCpuRam || reqPpuVram
    val byteWordData = Fill(4, reqData)
    val byteWordMask = UIntToOH(reqAddr(1, 0), 4)

    val o = offers(source)
    o.valid := pending && !reqLocal && !inFlightWrite
    o.txn := txnFor(reqAddr, 0.U, reqWrite, source)
    writeData(source) := inflightWriteData
    writeMask(source) := inflightWriteMask

    for ((r, hit) <- Seq((0, reqCpuRam), (1, reqPpuVram))) {
      bramOffers(r)(source).valid := pending && hit
      bramOffers(r)(source).word := reqAddr(10, 2)
      bramOffers(r)(source).write := reqWrite
      bramOffers(r)(source).data := byteWordData
      bramOffers(r)(source).mask := byteWordMask
    }

    val inflightByte = Reg(UInt(2.W))
    val inflightWord = Reg(UInt(23.W))
    when (anyAccepted(source)) {
      pending := false.B
      when (!reqWrite) {
        inFlightRead := true.B
        inflightByte := reqAddr(1, 0)
        inflightWord := reqAddr(24, 2)
      } .elsewhen (accepted(source)) {
        inFlightWrite := true.B
        inflightWriteData := byteWordData
        inflightWriteMask := byteWordMask
      }
    }
    when (inFlightWrite && engine.io.writeTake && engine.io.writeSource === source.U) {
      inFlightWrite := false.B
    }
    when (anyReadFor(source)) {
      inFlightRead := false.B
      dout := anyReadData(source).asTypeOf(Vec(4, UInt(8.W)))(inflightByte)
      bumpDoutGen()
      // Install SDRAM reads into this channel's 32-bit last-word cache unless
      // invalidated by a concurrent write to the same word. Skip local BRAM
      // reads so zero-page/stack/nametable accesses don't evict PRG/CHR cache.
      when (readFor(source) && !snoopInvalidateAll && !(snoopWriteValid && snoopWriteWord === inflightWord)) {
        cacheValid := true.B
        cacheWord := inflightWord
        cacheData := read.bits.data
      }
    }

    // Savestate restore of ch0/ch1 output latches (MiSTer sdram.sv ss_load)
    ssRestore.foreach { value =>
      when (first && io.ssLoad) {
        dout := value
        bumpDoutGen()
        cacheValid := false.B
      }
    }

    val outData = doutGenOpt match {
      case Some(doutGen) =>
        val dout1x = withClockAndReset(io.clk1x, io.reset1x) { RegNext(dout, 0.U(8.W)) }
        val doutGen1x = withClockAndReset(io.clk1x, io.reset1x) { RegNext(doutGen, 0.U(2.W)) }
        ch.dout := dout1x
        ch.busy := pending || inFlightRead || inFlightWrite || (doutGen =/= doutGen1x)
        dout1x
      case None =>
        ch.dout := dout
        ch.busy := pending || inFlightRead || inFlightWrite
        dout
    }
    (outData, pending || inFlightWrite)
  }

  val (ch0Dout, ch0Pending) = wireByteChannel(io.ch0, Source.Ch0, Some(io.ssIn(7, 0)), useDout1x = false)
  val (ch1Dout, _) = wireByteChannel(io.ch1, Source.Ch1, Some(io.ssIn(15, 8)), useDout1x = true)
  wireByteChannel(io.ch2, Source.Ch2, None, useDout1x = true)
  io.ch0Pending := ch0Pending
  io.ssOut := Cat(ch1Dout, ch0Dout)

  //////////////////////////////////
  // 64-bit Savestate storage port (2 x 32-bit burst at 0x180_0000..0x1FF_FFFF)
  //////////////////////////////////
  locally {
    val active = RegInit(false.B)
    val acceptedReg = RegInit(false.B)
    val doneFlag = RegInit(false.B)
    val reqAddr = Reg(UInt(25.W))
    val reqWrite = Reg(Bool())
    val reqData = Reg(UInt(64.W))
    val reqBe = Reg(UInt(8.W))
    val respLo = Reg(UInt(32.W))
    val respHi = Reg(UInt(32.W))

    val done1x = withClockAndReset(io.clk1x, io.reset1x) { RegNext(doneFlag, false.B) }
    when (first && done1x) {
      doneFlag := false.B
    }
    io.saveState.done := done1x
    io.saveState.dout := withClock(io.clk1x) { RegEnable(Cat(respHi, respLo), doneFlag && !done1x) }

    // Map 26-bit DWORD address from statemanager (0x0380_0000 + slot*0x80000)
    // into 8 MiB SDRAM region 0x180_0000..0x1FF_FFFF.
    val mappedAddr = SaveStateBase.U(25.W) + Cat(io.saveState.adr(20, 0), 0.U(2.W))

    when (first && io.saveState.ena && !active && !doneFlag && !done1x) {
      active := true.B
      acceptedReg := false.B
      reqAddr := mappedAddr
      reqWrite := !io.saveState.rnw
      reqData := io.saveState.din
      reqBe := io.saveState.be
    }

    val o = offers(Source.SaveState)
    o.valid := active && !acceptedReg
    // 2 words (words = 1) -> 64 bits in a single aligned 4-beat burst
    o.txn := txnFor(reqAddr, 1.U, reqWrite, Source.SaveState)
    writeData(Source.SaveState) := Mux(engine.io.writeIndex === 0.U, reqData(31, 0), reqData(63, 32))
    writeMask(Source.SaveState) := Mux(engine.io.writeIndex === 0.U, reqBe(3, 0), reqBe(7, 4))

    when (accepted(Source.SaveState)) {
      acceptedReg := true.B
    }
    // Complete write when the second word is taken by the engine
    when (active && acceptedReg && reqWrite && engine.io.writeTake &&
      engine.io.writeSource === Source.SaveState.U && engine.io.writeIndex === 1.U) {
      active := false.B
      doneFlag := true.B
    }
    when (readFor(Source.SaveState)) {
      when (read.bits.index === 0.U) {
        respLo := read.bits.data
      } .otherwise {
        respHi := read.bits.data
        active := false.B
        doneFlag := true.B
      }
    }
  }

  //////////////////////////////////
  // Bulk SDRAM DMA copy/clear engine (clk4x, 64-word LUT-RAM buffer, <= 8-word bursts)
  //////////////////////////////////
  // Transfers 256-byte chunks in <= 8-word SDRAM bursts (never crossing a 1 KiB row
  // boundary, and short enough that higher-priority Host QSPI reads during verify_file
  // never exceed their dummy-cycle budget). Achieves ~74 MiB/s copy and ~150 MiB/s clear,
  // loading 2 MiB ROMs (e.g. Action 52) in ~28 ms — well inside the 100 ms SETUP_TIMEOUT.
  locally {
    object DmaState extends ChiselEnum {
      val idle, readBurst, writeBurst = Value
    }

    val dmaState = RegInit(DmaState.idle)
    val doneFlag = RegInit(false.B)
    val isClear = Reg(Bool())
    val srcAddr = Reg(UInt(25.W))
    val dstAddr = Reg(UInt(25.W))
    val remWords = Reg(UInt(23.W))
    val chunkWords = Reg(UInt(7.W))
    val bufIdx = Reg(UInt(7.W))
    val burstWords = Reg(UInt(4.W))
    val inFlight = RegInit(false.B)

    // Single async read port + single write site -> Vivado RAM64M distributed RAM (~24 LUTs).
    val buf = Mem(DmaBufWords, UInt(32.W))

    dmaActive := dmaState =/= DmaState.idle

    val done1x = withClockAndReset(io.clk1x, io.reset1x) { RegNext(doneFlag, false.B) }
    when (first && done1x) {
      doneFlag := false.B
    }
    io.dma.done := done1x

    when (first && io.dma.enable && dmaState === DmaState.idle && !doneFlag && !done1x) {
      when (io.dma.wordCount === 0.U) {
        doneFlag := true.B
      } .otherwise {
        isClear := io.dma.clear
        srcAddr := Cat(io.dma.srcAddr(24, 2), 0.U(2.W))
        dstAddr := Cat(io.dma.dstAddr(24, 2), 0.U(2.W))
        remWords := io.dma.wordCount
        chunkWords := io.dma.wordCount.min(DmaBufWords.U)
        bufIdx := 0.U
        inFlight := false.B
        dmaState := Mux(io.dma.clear, DmaState.writeBurst, DmaState.readBurst)
      }
    }

    val isReading = dmaState === DmaState.readBurst
    val isWriting = dmaState === DmaState.writeBurst
    val curAddr = Mux(isReading, srcAddr, dstAddr)
    val avail = chunkWords - bufIdx
    val rowSpace = 256.U(9.W) - curAddr(9, 2)
    val burstLen = avail.min(DmaMaxBurstWords.U(7.W)).min(rowSpace)

    val o = offers(Source.Dma)
    o.valid := (isReading || isWriting) && !inFlight
    o.txn := txnFor(curAddr, (burstLen - 1.U)(3, 0), isWriting, Source.Dma)

    writeData(Source.Dma) := Mux(isClear, 0.U(32.W), buf.read((bufIdx + engine.io.writeIndex)(5, 0)))
    writeMask(Source.Dma) := "b1111".U

    when (accepted(Source.Dma)) {
      inFlight := true.B
      burstWords := burstLen(3, 0)
    }

    when (isReading && readFor(Source.Dma)) {
      buf.write((bufIdx + read.bits.index)(5, 0), read.bits.data)
      when (read.bits.last) {
        inFlight := false.B
        srcAddr := srcAddr + Cat(burstWords, 0.U(2.W))
        val nextBufIdx = bufIdx + burstWords
        when (nextBufIdx === chunkWords) {
          bufIdx := 0.U
          dmaState := DmaState.writeBurst
        } .otherwise {
          bufIdx := nextBufIdx
        }
      }
    }

    when (isWriting && inFlight && engine.io.writeTake &&
      engine.io.writeSource === Source.Dma.U && engine.io.writeIndex === (burstWords - 1.U)(3, 0)) {
      inFlight := false.B
      dstAddr := dstAddr + Cat(burstWords, 0.U(2.W))
      val nextBufIdx = bufIdx + burstWords
      when (nextBufIdx === chunkWords) {
        val nextRem = remWords - chunkWords
        remWords := nextRem
        when (nextRem === 0.U) {
          dmaState := DmaState.idle
          doneFlag := true.B
        } .otherwise {
          chunkWords := nextRem.min(DmaBufWords.U)
          bufIdx := 0.U
          dmaState := Mux(isClear, DmaState.writeBurst, DmaState.readBurst)
        }
      } .otherwise {
        bufIdx := nextBufIdx
      }
    }
  }
}
