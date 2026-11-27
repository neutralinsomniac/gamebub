package net.gamebub.core.psx

import chisel3._
import chisel3.util._
import lib.mem.{MemoryInterface, MemoryMap, RegisterMap}
import lib.fifo.RelatedClockFifo
import lib.mem.sram.AsyncSramController
import lib.video.Crt
import net.gamebub.framework.Core
import net.gamebub.framework.interface._
import psx.{PsxCore, PsxDisc, PsxFrameGrab, PsxMemory, PsxScanout, SdramEngine}
import xilinx.{MMCM, ODDRWrapper, XpmCdcHandshake}

object HandheldPsx {
  /**
   * Clocks: one MMCM, 50 MHz / 2 * 40.625 = 1015.625 MHz VCO, divided by
   * 30 / 15 / 10 for the core's clk1x / clk2x / clk3x (33.854 / 67.708 /
   * 101.5625 MHz; the console's 33.8688 MHz is 432 ppm faster, which no
   * single MMCM setting gets closer to with exact 1:2:3 ratios). The three
   * are phase-aligned, as the core requires (it moves signals between them
   * without synchronizers). clk3x is also the SDRAM clock; the SDRAM chips
   * get it inverted (through an ODDR) and a little later, from its own MMCM
   * output (`SdramClockPhaseNs`): commands and write data, launched on
   * clk3x's rising edge, are sampled a little over half a cycle later, and
   * the read data's window straddles the clk3x edge that captures it (the
   * budget is in core_psx.xdc).
   */
  val ClockInHz = 50_000_000
  val MmcmDivide = 2
  val MmcmMultiply = 40.625
  val MmcmVcoHz = ClockInHz.toDouble / MmcmDivide * MmcmMultiply
  val Clk3xDivider = 10
  val Clk2xDivider = 15
  val Clk1xDivider = 30
  val Clock1xHz = MmcmVcoHz / Clk1xDivider
  val Clock3xHz = MmcmVcoHz / Clk3xDivider
  /**
   * How much later than clk3x the SDRAM chips' clock is (before the
   * inversion). In steps of 1/8 VCO period (4.5 degrees of clk3x); Vivado
   * corrects other values with a critical warning.
   */
  val SdramClockPhaseNs = 1.6
  val SdramClockPhaseDegrees = {
    val step = 360.0 / (8 * Clk3xDivider)
    (360.0 * SdramClockPhaseNs * Clock3xHz / 1e9 / step).round * step
  }
  /** Host SPI clock, above the framework's 160 MHz minimum: 169.27 MHz. */
  val SpiDivider = 6
  require(MmcmVcoHz / SpiDivider > 160e6)
  /**
   * The DAC runs at the SPU's own rate, clk1x / 768 (44.08 kHz), from an
   * output at 512 times that ([[AudioV1]]): 22.57 MHz. 512 * 45 = 768 * 30
   * VCO periods, so both sides' sample periods are the same length exactly.
   */
  val AudioDivider = 45
  require(512 * AudioDivider == 768 * Clk1xDivider)

  /**
   * The core's NTSC frame in its synchronous video timing (the only one
   * used here): 263 lines of 2172 clk1x cycles. PAL frames are longer; the
   * display follows with its vertical front porch.
   */
  val FramePeriod = 263.0 * 2172 / Clock1xHz


  object CommandState extends ChiselEnum {
    val idle, busy, error, done = Value
  }

  /** Host memory map (32-bit words). */
  object HostMap {
    /**
     * SDRAM: chip 0 at 0x3000_0000 (main RAM at 0; the BIOS slots, 512 KiB
     * each, US / Japan / Europe, from 8 MiB), chip 1 at 0x3200_0000 (the
     * core's DDR3 space: the memory cards at 1 and 2 MiB, see [[Card]]; the
     * save-state slots from 16 MiB, see [[SaveState]]).
     */
    val Sdram = 0x3000_0000L
    val Bios = Sdram + 0x80_0000
    /** The disc's sector buffer, where the firmware writes the disc reader's file reads (see [[psx.PsxDisc]]). */
    val DiscSector = 0x7000_0000L
  }

  /**
   * File IDs (files.json): the disc, the BIOS for each region (slots 0-2,
   * the core's region codes), the memory cards in slots 1 and 2 and the
   * save-state slots (6-9 for slots 1-4). The disc and the files named like
   * it, its cue sheet (10) and image (11), are on demand: the disc reader
   * reads them (see [[psx.PsxDisc]]); a write to the disc's ID is a disc
   * change.
   */
  object FileId {
    val Disc = 0
    val BiosUs = 1
    val BiosJapan = 2
    val BiosEurope = 3
    val Card1 = 4
    val Card2 = 5
    val State1 = 6
  }

  /** The memory cards: raw 128 KiB images in the core's DDR3 space, slot 1's at 1 MiB, slot 2's at 2 MiB. */
  object Card {
    val Size = 0x2_0000
    val DdrBase = Seq(0x10_0000, 0x20_0000)
    /**
     * The 128-byte frame that the BIOS's card routines write whenever they
     * find a card (to clear its "new card" flag); it holds no save data.
     */
    val WriteTestFrame = 63
  }

  /**
   * Save states: four slots of 4 MiB in the core's DDR3 space from 224 MiB
   * (chip 1 at 16 MiB, see [[psx.PsxMemory.ddramToChip]]; host 0x3300_0000
   * on). A slot's file is the slot as it is, header included (the layout of
   * the MiSTer's `.ss` files).
   */
  object SaveState {
    val Slots = 4
    val Size = 0x40_0000
    /** Requests written to register 0x0014. */
    val RequestSave = 1
    val RequestLoad = 2
    /**
     * clk1x cycles to wait for the core to take a request: it does within a
     * few cycles, or not at all (a load from a slot whose header it does not
     * recognize).
     */
    val StartTimeout = 1024
    /**
     * How the last request ended (register 0x001C), 0 while it is in
     * progress: done, a load of a slot holding no state, or one the core
     * did not take (`StartTimeout`).
     */
    val ResultDone = 1
    val ResultEmpty = 2
    val ResultNotTaken = 3

    object Step extends ChiselEnum {
      val idle, request, starting, busy = Value
    }
  }
}

/**
 * The MiSTer PSX core on the Game Bub (rev 4: needs both SDRAM chips).
 *
 * Memory: main RAM, BIOS, VRAM, memory cards and save states in the SDRAM
 * ([[psx.PsxMemory]]), SPU RAM in the SRAM. Video: the core's own video
 * output is not used (it would read VRAM a second time); the display is
 * scanned out of VRAM here ([[psx.PsxScanout]]).
 */
class HandheldPsx extends Module with Core {
  import HandheldPsx._

  val displayDivider = (MmcmVcoHz / ClocksV0.getClockDisplayHz(FramePeriod)._1).floor.toInt

  val io = IO(new Bundle {
    val clocks = new ClocksV0(
      clockSystemHz = Clock1xHz.toInt,
      clockDisplayHz = (MmcmVcoHz / displayDivider).toInt,
      clockSpiHz = (MmcmVcoHz / SpiDivider).toInt,
    )
    val video = new VideoPullV0(framePeriod = FramePeriod, latency = PsxScanout.Latency)
    val audio = new AudioV1()
    val host = new HostV0()
    val input = new InputExtendedV0(numSlots = 4, hasRumble = true)
    val sram = new SramV0()
    val sdram = new SdramV0(chips = 2, dataDirPerBit = true)
  })

  //////////////////////////////////
  // Clocks
  //////////////////////////////////
  val mmcm = Module(new MMCM(
    clockInHz = ClockInHz,
    divide = MmcmDivide,
    multiply = MmcmMultiply,
    clockOutConfig = Seq(
      MMCM.ClockOut(Clk3xDivider),
      MMCM.ClockOut(Clk2xDivider),
      MMCM.ClockOut(Clk1xDivider),
      MMCM.ClockOut(displayDivider),
      MMCM.ClockOut(SpiDivider),
      MMCM.ClockOut(Clk3xDivider, phase = SdramClockPhaseDegrees), // SDRAM chips
      MMCM.ClockOut(AudioDivider),
    )
  ))
  mmcm.io.clockIn := io.clocks.clockIn50M
  mmcm.io.powerDown := false.B
  val clk3x = mmcm.io.clockOuts(0)
  val clk2x = mmcm.io.clockOuts(1)
  io.clocks.clockOutSystem := mmcm.io.clockOuts(2)
  io.clocks.clockOutDisplay := mmcm.io.clockOuts(3)
  io.clocks.clockOutSpi := mmcm.io.clockOuts(4)
  io.clocks.locked := mmcm.io.locked
  // This module's own clock is the system clock, i.e. clk1x.
  val clk1x = clock
  val reset2x = withClock(clk2x) { RegNext(RegNext(reset.asBool, true.B), true.B) }
  val reset3x = withClock(clk3x) { RegNext(RegNext(reset.asBool, true.B), true.B) }

  //////////////////////////////////
  // Framework state (driven by the command interface below)
  //////////////////////////////////
  /** The host has finished loading files (SetupComplete). */
  val regCoreSetup = RegInit(false.B)
  /** The core is halted, i.e. held in reset: before CoreRun and after CoreHalt. */
  val regCoreReset = RegInit(true.B)
  /** The core has the user's focus; it is paused otherwise (the pause menu takes it). */
  val regCoreFocus = RegInit(false.B)
  /** A one-cycle reset requested through register 0x2000. */
  val regCoreResetOnce = RegInit(false.B)
  regCoreResetOnce := false.B

  /** Pulse: the host has put another disc in (a write to the disc's file, as a disc change from the pause menu does). */
  val discChanged = WireDefault(false.B)
  /** Files loaded: the BIOS slots. */
  val biosLoaded = RegInit(VecInit(Seq.fill(3)(false.B)))
  val coreRunPulse = WireDefault(false.B)
  val disc = Module(new PsxDisc)

  //////////////////////////////////
  // Host registers
  //////////////////////////////////
  // N.B. the last field is bit 0 of the register.
  val configReg = RegInit(0x103.U(9.W).asTypeOf(new Bundle {
    /** Bit 8: PAL video timing if the region is Europe (bit 2 is ignored). */
    val videoAuto = Bool()
    /** Bit 7: fixed vertical blanking (upstream option). */
    val fixedVBlank = Bool()
    /** Bit 6: the controllers are DualShocks (analog sticks and rumble). */
    val dualShock = Bool()
    /** Bit 5: the controllers are analog controllers. */
    val analog = Bool()
    /** Bits 4-3: multitap on port 1 (0 off, 1 digital, 2 analog). */
    val multitap = UInt(2.W)
    /** Bit 2: PAL video timing. */
    val pal = Bool()
    /** Bits 1-0: console region (0 US, 1 Japan, 2 Europe, 3 the disc's). */
    val region = UInt(2.W)
  }))
  /**
   * Register 0x0024 bit 0, which this tree's firmware sets (`firmware_features`
   * in core.json): it leaves a file alone when `FILE_READ_START` answers 0.
   * Other firmware, the stock one among them, saves what the answer says,
   * and empties the file for 0; without the bit, a loaded memory card and a
   * held save state are always answered with their full size.
   */
  val regSkipUnchanged = RegInit(false.B)
  /** The CRT effect's settings (register 0x0020; see [[Crt]]): a 25 % magenta / green mask, 75 % scanlines, soft. */
  val crtReg = RegInit(0x36.U(6.W).asTypeOf(new Crt.Settings))
  val statusWire = Wire(UInt(8.W))
  /**
   * Save states (see below): the slot (register 0x0018), a request (written
   * to 0x0014: [[SaveState.RequestSave]] or [[SaveState.RequestLoad]]) and
   * the slots' status (read from 0x0014: bit 9 the core's save-state machine
   * busy, 8 a request in progress, 7-4 the slots saved since the host last
   * saved them, 3-0 the slots holding a state), and how the last request
   * ended (read from 0x001C, see [[SaveState.ResultDone]]; a request clears
   * it).
   */
  val stateSlot = RegInit(0.U(2.W))
  val stateRequest = RegInit(0.U(2.W))
  val stateStatus = Wire(UInt(10.W))
  val stateResult = RegInit(0.U(2.W))
  /** Register 0x0014 is written: the strobe and data, acted on below. */
  val stateWriteLevel = WireDefault(false.B)
  val stateWriteData = WireDefault(0.U(2.W))
  /** The clk1x cycles the last save or load took, from the request. */
  val stateCycles = RegInit(0.U(32.W))
  /** A save or load is in progress. */
  val stateActive = Wire(Bool())
  val discSectorInterface = Wire(new MemoryInterface(addressWidth = 12, dataWidth = 32))
  // Statistics (the firmware logs them when the game is paused, clearing
  // each by writing it; 0x1000 / 0x1004 are the stall / run cycles every
  // core has, here the clk1x cycles with a main RAM access outstanding and
  // those with the core running).
  val statMemoryWait = RegInit(0.U(32.W))
  val statRun = RegInit(0.U(32.W))
  val statRowHits = Wire(UInt(32.W))
  val statRowConflicts = Wire(UInt(32.W))
  /** Debug snapshots: the core's errors (see [[PsxCore]]), its CPU's fetch
   * address, and its display (bit 27 disabled, 26 24-bit, 25 interlaced, 24
   * PAL, 23-21 horizontal mode, 20-11 height, 10-0 width). */
  val debugErrors = Wire(UInt(16.W))
  val debugPc = Wire(UInt(32.W))
  val debugVideo = Wire(UInt(28.W))
  /** GP1(07h): the vertical display range (first line 9-0, end 19-10). */
  val debugRange = Wire(UInt(20.W))
  /** MDECSTAT, the DMA controller's state, CPU / DMA flags (see psx_top.vhd, dma.vhd). */
  val debugMdec = Wire(UInt(32.W))
  val debugDma = Wire(UInt(32.W))
  val debugFlags = Wire(UInt(16.W))
  /** GP1(06h); the display area's VRAM position (x 9-0, y 24-16); scanout underruns. */
  val debugHRange = Wire(UInt(24.W))
  val debugOffset = Wire(UInt(25.W))
  val debugUnderruns = Wire(UInt(32.W))
  /** Clear pulses, by counter (0x1000 + 4 * index). */
  val statClear = WireDefault(VecInit(Seq.fill(7)(false.B)))
  def statEntry(index: Int, value: UInt) = (0x1000 + 4 * index) -> RegisterMap.Entry(32,
    RegisterMap.ReadFn(_ => value),
    RegisterMap.WriteFn((write, _) => { statClear(index) := write }))

  val registerInterface = Wire(new MemoryInterface(addressWidth = 16, dataWidth = 32))
  val sdramHost = Wire(new MemoryInterface(addressWidth = 26, dataWidth = 32))
  val commandInterface = Wire(new MemoryInterface(addressWidth = 16, dataWidth = 32))
  val memoryMap = MemoryMap(
    addressWidth = 32,
    dataWidth = 32,
    entries = Seq(
      0x0.U(4.W) -> registerInterface,
      0x3.U(4.W) -> sdramHost,
      0x7.U(4.W) -> discSectorInterface,
      0xF0.U(8.W) -> commandInterface,
    ))
  io.host.mem.unsafe :<>= memoryMap.unsafe
  memoryMap.writeStrobe := "b1111".U

  registerInterface <> RegisterMap(
    addressWidth = 16,
    dataWidth = 32,
    entries = Seq(
      0x0000 -> RegisterMap.Entry.rw(configReg),
      0x0014 -> RegisterMap.Entry(32,
        RegisterMap.ReadFn(_ => stateStatus),
        RegisterMap.WriteFn((write, data) => {
          stateWriteLevel := write
          stateWriteData := data(1, 0)
        })),
      0x0018 -> RegisterMap.Entry.rw(stateSlot),
      0x001C -> RegisterMap.Entry.r(stateResult),
      0x0020 -> RegisterMap.Entry.rw(crtReg),
      0x0024 -> RegisterMap.Entry.rw(regSkipUnchanged),
      0x0100 -> RegisterMap.Entry.r(statusWire),
      statEntry(0, statMemoryWait),
      statEntry(1, statRun),
      statEntry(2, statRowHits),
      statEntry(3, statRowConflicts),
      statEntry(4, disc.io.sectorReads),
      statEntry(5, disc.io.readErrors),
      statEntry(6, disc.io.worstWait),
      // Debug snapshots (writes ignored)
      0x101C -> RegisterMap.Entry.r(debugErrors),
      0x1020 -> RegisterMap.Entry.r(debugPc),
      0x1024 -> RegisterMap.Entry.r(debugVideo),
      0x1030 -> RegisterMap.Entry.r(debugRange),
      0x1034 -> RegisterMap.Entry.r(debugMdec),
      0x1038 -> RegisterMap.Entry.r(debugDma),
      0x103C -> RegisterMap.Entry.r(debugFlags),
      0x1040 -> RegisterMap.Entry.r(debugHRange),
      0x1044 -> RegisterMap.Entry.r(debugOffset),
      0x1048 -> RegisterMap.Entry.r(debugUnderruns),
      0x104C -> RegisterMap.Entry.r(stateCycles),
      0x1028 -> RegisterMap.Entry.r(disc.io.debugState),
      0x102C -> RegisterMap.Entry.r(disc.io.lastLba),
      // The disc's region (bit 2: recognized; bits 1-0: 0 US, 1 Japan, 2 Europe)
      0x1100 -> RegisterMap.Entry.r(Cat(disc.io.region.valid, disc.io.region.bits)),
      0x2000 -> RegisterMap.Entry(32,
        RegisterMap.ReadFn(_ => 0.U),
        RegisterMap.WriteFn((write, data) => { when (write && data(0)) { regCoreResetOnce := true.B } })),
    ),
  )

  //////////////////////////////////
  // Memory
  //////////////////////////////////
  val memory = withClockAndReset(clk3x, reset3x) {
    Module(new PsxMemory(SdramEngine.Config(clockHz = Clock3xHz, sourceBits = PsxMemory.SourceBits)))
  }
  memory.io.clk1x := clk1x
  memory.io.reset1x := reset.asBool
  memory.io.clk2x := clk2x
  memory.io.reset2x := reset2x
  memory.io.host <> sdramHost
  val memoryReady = RegNext(RegNext(memory.io.ready, false.B), false.B)

  // SDRAM pins. The chips' clock is clk3x inverted and delayed (see the
  // companion object; core_psx.xdc names this ODDR).
  val sdramClockOut = withClockAndReset(mmcm.io.clockOuts(5), false.B) { Module(new ODDRWrapper(initial = false)) }
  sdramClockOut.io.D1 := false.B
  sdramClockOut.io.D2 := true.B
  io.sdram.clock := sdramClockOut.io.Q.asClock
  io.sdram.cke := Fill(2, true.B)
  io.sdram.cs := memory.io.pins.csN
  io.sdram.ras := memory.io.pins.rasN
  io.sdram.cas := memory.io.pins.casN
  io.sdram.we := memory.io.pins.weN
  io.sdram.dqm := memory.io.pins.dqm
  io.sdram.bank := memory.io.pins.bank
  io.sdram.address := memory.io.pins.address
  io.sdram.dataOut := memory.io.pins.dqOut
  io.sdram.dataDir := memory.io.pins.dqOe
  memory.io.pins.dqIn := io.sdram.dataIn

  // Row statistics: clk3x pulses, counted there and read here.
  withClockAndReset(clk3x, reset3x) {
    def counter(event: Bool, clear: Bool): UInt = {
      val count = RegInit(0.U(32.W))
      when (RegNext(clear, false.B)) {
        count := 0.U
      } .elsewhen (event) {
        count := count + 1.U
      }
      count
    }
    statRowHits := RegNext(counter(RegNext(memory.io.rowHit, false.B), statClear(2)), 0.U)
    statRowConflicts := RegNext(counter(RegNext(memory.io.rowConflict, false.B), statClear(3)), 0.U)
  }

  //////////////////////////////////
  // Core
  //////////////////////////////////
  val core = Module(new PsxCore)
  debugErrors := core.io.debug_errors
  debugPc := core.io.debug_pc
  debugVideo := Cat(
    core.io.displayDisable, core.io.colorDepth24, core.io.video_interlace, core.io.video_isPal,
    core.io.video_hResMode, core.io.DisplayHeight, core.io.DisplayWidth)
  debugRange := core.io.vDisplayRange
  debugMdec := core.io.debug_mdec
  debugDma := core.io.debug_dma
  debugFlags := core.io.debug_flags
  debugHRange := core.io.hDisplayRange
  debugOffset := Cat(core.io.DisplayOffsetY, 0.U(6.W), core.io.DisplayOffsetX)
  val hostReset = reset.asBool || regCoreReset || regCoreResetOnce || !memoryReady || disc.io.holdCore
  core.io.clk1x := clk1x
  core.io.clk2x := clk2x
  core.io.clk3x := clk3x
  val coreReset = RegNext(hostReset, true.B)
  core.io.reset := coreReset
  // The pause menu's pause is lifted for a save or load: the core's save
  // states stop the console themselves, where it can stop. (Stopped by the
  // menu, it may have work in hand, which a pause holds there.)
  core.io.pause := !regCoreFocus && !stateActive

  core.io.REPRODUCIBLEGPUTIMING := false.B
  core.io.LIMITREADSPEED := false.B
  core.io.fixedVBlank := configReg.fixedVBlank
  core.io.SPUIRQTrigger := false.B
  core.io.REPRODUCIBLESPUDMA := false.B
  // Region: the setting, or the disc's (US if unknown); PAL with Europe
  // unless set. The BIOS is the region's if it was loaded, else the first
  // one that was (a BIOS from another region shows its own menu, but does
  // not boot the disc).
  val region = Mux(configReg.region === 3.U,
    Mux(disc.io.region.valid, disc.io.region.bits, PsxDisc.Region.Us.U), configReg.region)
  val regionReg = RegNext(region, 0.U)
  val biosSlot = Mux(biosLoaded(regionReg), regionReg, PriorityEncoder(biosLoaded.asUInt))
  core.io.biosregion := RegNext(biosSlot, 0.U)

  // Main RAM / BIOS
  memory.io.ram.ena := core.io.ram_ena
  memory.io.ram.adr := core.io.ram_Adr
  memory.io.ram.rnw := core.io.ram_rnw
  memory.io.ram.be := core.io.ram_be
  memory.io.ram.dataWrite := core.io.ram_dataWrite
  memory.io.ram.dma := core.io.ram_dma
  memory.io.ram.cntDma := core.io.ram_cntDMA
  memory.io.ram.cache := core.io.ram_cache
  core.io.ram_done := memory.io.ram.done
  core.io.ram_dataRead32 := memory.io.ram.dataRead
  core.io.dma_reqprocessed := memory.io.ram.dmaReqProcessed
  core.io.dma_wr := memory.io.ram.dmaWr
  core.io.dma_data := memory.io.ram.dmaData
  core.io.cache_wr := memory.io.ram.cacheWr
  core.io.cache_data := memory.io.ram.cacheData
  core.io.cache_addr := memory.io.ram.cacheAddr
  memory.io.ram.dmafifoAdr := core.io.ram_dmafifo_adr
  memory.io.ram.dmafifoData := core.io.ram_dmafifo_data
  memory.io.ram.dmafifoEmpty := core.io.ram_dmafifo_empty
  core.io.ram_dmafifo_read := memory.io.ram.dmafifoRead

  // VRAM etc.
  memory.io.ddram.burstCnt := core.io.DDRAM_BURSTCNT
  memory.io.ddram.addr := core.io.DDRAM_ADDR
  memory.io.ddram.rd := core.io.DDRAM_RD
  memory.io.ddram.din := core.io.DDRAM_DIN
  memory.io.ddram.be := core.io.DDRAM_BE
  memory.io.ddram.we := core.io.DDRAM_WE
  core.io.DDRAM_BUSY := memory.io.ddram.busy
  core.io.DDRAM_DOUT := memory.io.ddram.dout
  core.io.DDRAM_DOUT_READY := memory.io.ddram.doutReady

  // CD. A disc change is MiSTer's: the core gets the new disc's track table
  // while it runs, and its drive stops, shows the lid open for a moment, and
  // spins the new disc up. The console is not reset, and the region stays
  // the first disc's.
  core.io.region := regionReg
  core.io.hasCD := disc.io.hasDisc
  core.io.LIDopen := false.B
  disc.io.sector <> discSectorInterface
  io.host.commandCore <> disc.io.commandCore
  disc.io.discChanged := RegNext(discChanged, false.B)
  disc.io.start := coreRunPulse
  disc.io.coreReset := coreReset
  disc.io.hpsReq := core.io.cd_hps_req
  disc.io.hpsLba := core.io.cd_hps_lba
  core.io.cd_hps_ack := disc.io.hpsAck
  core.io.cd_hps_write := disc.io.hpsWrite
  core.io.cd_hps_data := disc.io.hpsData
  core.io.trackinfo_data := disc.io.trackinfoData
  core.io.trackinfo_addr := disc.io.trackinfoAddr
  core.io.trackinfo_write := disc.io.trackinfoWrite
  disc.io.clearSectorReads := statClear(4)
  disc.io.clearReadErrors := statClear(5)
  disc.io.clearWorstWait := statClear(6)

  // Main RAM waits (from the request to its completion) and run cycles.
  locally {
    val waiting = RegInit(false.B)
    when (core.io.ram_ena) {
      waiting := true.B
    } .elsewhen (core.io.ram_done || core.io.dma_wr) {
      waiting := false.B
    }
    when (statClear(0)) {
      statMemoryWait := 0.U
    } .elsewhen (waiting) {
      statMemoryWait := statMemoryWait + 1.U
    }
    when (statClear(1)) {
      statRun := 0.U
    } .elsewhen (!coreReset && !core.io.isPaused) {
      statRun := statRun + 1.U
    }
  }

  // Memory cards: the host loads a card's image straight into the core's
  // DDR3 space while the core is held, and saves it from there; the core's
  // own load / save path (memcard.vhd, through the MiSTer's HPS) is not
  // used. A card is inserted if its file was loaded. Each card remembers
  // whether the core has written to it since the host last saved it (but
  // for the write-test frame, which every game that looks at a card writes).
  val cardLoaded = RegInit(VecInit(Seq.fill(2)(false.B)))
  /** clk1x pulses: the host is saving the card, with what the core has written so far. */
  val cardSaving = WireDefault(VecInit(Seq.fill(2)(false.B)))
  val cardWritten = withClockAndReset(clk2x, reset2x) {
    val saving = RegNext(cardSaving, VecInit(Seq.fill(2)(false.B)))
    VecInit(Card.DdrBase.zipWithIndex.map { case (base, i) =>
      val written = RegInit(false.B)
      // DDRAM_ADDR counts 64-bit words: 16 to a frame.
      val sizeBits = log2Ceil(Card.Size)
      val address = core.io.DDRAM_ADDR
      val inCard = address(24, sizeBits - 3) === (base >> sizeBits).U
      val frame = address(sizeBits - 4, 4)
      when (core.io.DDRAM_WE && inCard && frame =/= Card.WriteTestFrame.U) {
        written := true.B
      } .elsewhen (saving(i)) {
        // (Writes up to here are in what the host reads after this.)
        written := false.B
      }
      written
    })
  }
  core.io.memcard1_load := false.B
  core.io.memcard2_load := false.B
  core.io.memcard_save := false.B
  core.io.memcard1_mounted := false.B
  core.io.memcard1_available := cardLoaded(0)
  core.io.memcard1_ack := false.B
  core.io.memcard1_write := false.B
  core.io.memcard1_addr := 0.U
  core.io.memcard1_dataIn := 0.U
  core.io.memcard2_mounted := false.B
  core.io.memcard2_available := cardLoaded(1)
  core.io.memcard2_ack := false.B
  core.io.memcard2_write := false.B
  core.io.memcard2_addr := 0.U
  core.io.memcard2_dataIn := 0.U

  // Save states: the core saves the whole console (its registers, main RAM,
  // VRAM, SPU RAM) into a slot in its DDR3 space, and loads it back from
  // there (savestates.vhd: it pauses the core first, if the pause menu has
  // not, and resets it to load). The host loads each slot from its file
  // before the core runs, and saves the slots the core has saved into since
  // (FILE_READ_START answers 0 bytes for the others). A slot holds a state
  // if its file was loaded or the core has saved into it, and the core finds
  // the state's header there; a save that does not finish (the core is
  // reset first) leaves its slot without one, its old state overwritten in
  // part.
  /** The slots holding a state, the slots saved into since the host saved them. */
  val stateHeld = RegInit(VecInit(Seq.fill(SaveState.Slots)(false.B)))
  val stateSaved = RegInit(VecInit(Seq.fill(SaveState.Slots)(false.B)))
  /**
   * Pulses: a state has been loaded into the slot from its file. The core
   * takes it as holding one: it only checks the slots after a reset, and the
   * host loads them again without one when the disc is changed (the states
   * are the disc's).
   */
  val stateFileLoaded = WireDefault(VecInit(Seq.fill(SaveState.Slots)(false.B)))
  core.io.validSStates_set := RegNext(stateFileLoaded.asUInt, 0.U)
  // One cycle per host write: the register interface holds its strobe for
  // two cycles or more (see HandheldSnes), and a request it latched again
  // after the state machine took it would run twice (or, for a load of an
  // empty slot, clear its result).
  val stateWrite = stateWriteLevel && !RegNext(stateWriteLevel, false.B)
  when (stateWrite) {
    stateRequest := stateWriteData
  }
  locally {
    import SaveState.Step
    val step = RegInit(Step.idle)
    val slot = RegInit(0.U(2.W))
    val saving = Reg(Bool())
    val timer = Reg(UInt(log2Ceil(SaveState.StartTimeout + 1).W))
    val held = stateHeld.asUInt & core.io.validSStates
    // The core takes a request on the rising edge, and needs the slot to
    // stay until it is done.
    core.io.save_state := step === Step.request && saving
    core.io.load_state := step === Step.request && !saving
    core.io.savestate_number := slot
    stateActive := step =/= Step.idle
    stateStatus := Cat(core.io.savestate_busy, stateActive, stateSaved.asUInt, held)
    // The result of a request that has ended, unless another one is
    // waiting (its own result is to come).
    def finish(result: Int): Unit = {
      when (stateRequest === 0.U) { stateResult := result.U }
    }
    switch (step) {
      is (Step.idle) {
        // (Busy without a request: clearing the memory after a reset.)
        when (stateRequest =/= 0.U && !core.io.savestate_busy) {
          val save = stateRequest === SaveState.RequestSave.U
          val load = stateRequest === SaveState.RequestLoad.U
          stateRequest := 0.U
          when (save || (load && held(stateSlot))) {
            step := Step.request
            slot := stateSlot
            saving := save
            when (save) {
              stateHeld(stateSlot) := false.B
              stateSaved(stateSlot) := false.B
            }
          } .elsewhen (load) {
            stateResult := SaveState.ResultEmpty.U
          }
        }
      }
      is (Step.request) {
        step := Step.starting
        timer := 0.U
        stateCycles := 0.U
      }
      is (Step.starting) {
        timer := timer + 1.U
        when (core.io.savestate_busy) {
          step := Step.busy
        } .elsewhen (timer === SaveState.StartTimeout.U) {
          step := Step.idle
          finish(SaveState.ResultNotTaken)
        }
      }
      is (Step.busy) {
        when (!core.io.savestate_busy) {
          step := Step.idle
          finish(SaveState.ResultDone)
          when (saving) {
            stateHeld(slot) := true.B
            stateSaved(slot) := true.B
          }
        }
      }
    }
    when (step === Step.starting || step === Step.busy) {
      stateCycles := stateCycles + 1.U
    }
    when (stateWrite && stateWriteData =/= 0.U) {
      stateResult := 0.U
    }
    // A reset ends a save or load (the core's too).
    when (coreReset) {
      step := Step.idle
      stateRequest := 0.U
    }
  }

  //////////////////////////////////
  // SPU RAM (SRAM, 16-bit accesses)
  //////////////////////////////////
  val sramController = Module(new AsyncSramController(addressWidth = 18, dataWidth = 16, registeredOutputs = true))
  io.sram.ceN := false.B
  io.sram.weN := sramController.io.signals.weN
  io.sram.oeN := sramController.io.signals.oeN
  io.sram.writeMaskN := sramController.io.signals.writeMaskN
  io.sram.address := sramController.io.signals.address
  sramController.io.signals.dataIn := io.sram.dataIn
  io.sram.dataOut := sramController.io.signals.dataOut
  io.sram.dataDir := sramController.io.signals.dataDir
  locally {
    // The SPU's requests pulse for one cycle and wait for `done`; it only
    // ever uses the low halfword. The controller takes a request in the
    // cycle it pulses (the SPU's budget per sample is tight) and sees it
    // held from the registers until `done`.
    val pending = RegInit(false.B)
    val address = Reg(UInt(18.W))
    val write = Reg(Bool())
    val data = Reg(UInt(16.W))
    val mask = Reg(UInt(2.W))
    val ena = core.io.spuram_ena
    when (ena) {
      pending := true.B
      address := core.io.spuram_Adr(18, 1)
      write := !core.io.spuram_rnw
      data := core.io.spuram_dataWrite(15, 0)
      mask := core.io.spuram_be(1, 0)
    }
    val mem = sramController.io.mem
    mem.enable := ena || pending
    mem.address := Mux(ena, core.io.spuram_Adr(18, 1), address)
    mem.write := Mux(ena, !core.io.spuram_rnw, write)
    mem.dataWrite := Mux(ena, core.io.spuram_dataWrite(15, 0), data)
    mem.writeStrobe := Mux(ena, core.io.spuram_be(1, 0), mask)
    when (mem.done) {
      pending := false.B
    }
    core.io.spuram_done := mem.done
    core.io.spuram_dataRead := Cat(0.U(16.W), mem.dataRead)
  }

  //////////////////////////////////
  // Input
  //////////////////////////////////
  // The framework's input slots: port 1 is slot 0 (the handheld, or on the
  // dock its first gamepad), port 2 slot 1 (the dock's second gamepad),
  // plugged in while it is connected. With multitap enabled (digital or
  // analog), all four slots map to players 1-4 on port 1 (slots 2-4 present
  // while connected). On the handheld, Select is a modifier for L2 / R2:
  // Select + L is L2, Select + R is R2; Select alone is Select. A gamepad's
  // trigger pulled more than half way is L2 / R2 too. A DualShock in digital
  // mode takes the left stick as the D-pad as well (the core does that for a
  // digital controller and for a digital multitap). On a DualShock (when
  // multitap is off), Select + Start is the Analog button: it toggles the
  // controller's analog mode, and the game sees neither button until both are
  // let go. With a shoulder button already held, the game gets Select + Start
  // instead (a common soft reset).
  val multitapDigital = configReg.multitap === 1.U
  val multitapAnalog = configReg.multitap === 2.U
  val multitapOn = multitapDigital || multitapAnalog
  locally {
    import PsxCore.Button
    // Whether a controller's Select + Start is down as its Analog button, and
    // whether to hide Select and Start from the game.
    def analogButton(select: Bool, start: Bool, shoulders: Bool): (Bool, Bool) = {
      val down = !multitapOn && configReg.dualShock && select && start && !shoulders
      val hiding = RegInit(false.B)
      when (down) {
        hiding := true.B
      } .elsewhen (!select && !start) {
        hiding := false.B
      }
      (down, down || hiding)
    }
    // A pulse at each press. The handheld's buttons are not debounced, so it
    // only re-arms once released for 2^20 cycles (31 ms).
    def press(down: Bool): Bool = {
      val upFor = RegInit(~0.U(20.W))
      when (down) {
        upFor := 0.U
      } .elsewhen (!upFor.andR) {
        upFor := upFor + 1.U
      }
      val armed = RegInit(true.B)
      val pulse = down && armed
      when (pulse) {
        armed := false.B
      } .elsewhen (upFor.andR) {
        armed := true.B
      }
      pulse
    }

    def portButtons(slot: InputExtendedV0.Slot, stickAsDpad: Bool, hide: Bool): UInt = {
      val b = slot.buttons
      val analog = slot.analog
      val shift = slot.deviceType === InputExtendedV0.DeviceType.Handheld && b.select
      val buttons = Wire(Vec(16, Bool()))
      buttons(Button.Cross) := b.b
      buttons(Button.Circle) := b.a
      buttons(Button.Square) := b.y
      buttons(Button.Triangle) := b.x
      buttons(Button.L1) := b.l1 && !shift
      buttons(Button.R1) := b.r1 && !shift
      buttons(Button.L2) := b.l2 || analog.leftTrigger > 128.U || b.l1 && shift
      buttons(Button.R2) := b.r2 || analog.rightTrigger > 128.U || b.r1 && shift
      buttons(Button.Select) := b.select && !(shift && (b.l1 || b.r1)) && !hide
      buttons(Button.Start) := b.start && !hide
      buttons(Button.Up) := b.up || stickAsDpad && analog.leftY <= (-64).S
      buttons(Button.Down) := b.down || stickAsDpad && analog.leftY >= 64.S
      buttons(Button.Left) := b.left || stickAsDpad && analog.leftX <= (-64).S
      buttons(Button.Right) := b.right || stickAsDpad && analog.leftX >= 64.S
      buttons(Button.L3) := b.l3
      buttons(Button.R3) := b.r3
      buttons.asUInt
    }
    val Seq(port1, port2, port3, port4) = io.input.slots
    val Seq((port1Analog, port1Hide), (port2Analog, port2Hide)) = Seq(port1, port2).map { slot =>
      val b = slot.buttons
      analogButton(b.select, b.start, b.l1 || b.r1 || b.l2 || b.r2)
    }
    core.io.ToggleDS := RegNext(Cat(press(port2Analog), press(port1Analog)), 0.U)
    val stickAsDpad = core.io.padMode.asBools.map(analogMode => !multitapOn && configReg.dualShock && !analogMode)
    core.io.pad_buttons := RegNext(portButtons(port1, stickAsDpad(0), port1Hide), 0.U)
    core.io.pad_lx := RegNext(port1.analog.leftX.asUInt, 0.U)
    core.io.pad_ly := RegNext(port1.analog.leftY.asUInt, 0.U)
    core.io.pad_rx := RegNext(port1.analog.rightX.asUInt, 0.U)
    core.io.pad_ry := RegNext(port1.analog.rightY.asUInt, 0.U)
    core.io.PadPortEnable2 := RegNext(port2.active, false.B)
    core.io.pad2_buttons := RegNext(portButtons(port2, stickAsDpad(1), port2Hide), 0.U)
    core.io.pad2_lx := RegNext(port2.analog.leftX.asUInt, 0.U)
    core.io.pad2_ly := RegNext(port2.analog.leftY.asUInt, 0.U)
    core.io.pad2_rx := RegNext(port2.analog.rightX.asUInt, 0.U)
    core.io.pad2_ry := RegNext(port2.analog.rightY.asUInt, 0.U)
    core.io.PadPortEnable3 := RegNext(port3.active, false.B)
    core.io.pad3_buttons := RegNext(portButtons(port3, false.B, false.B), 0.U)
    core.io.pad3_lx := RegNext(port3.analog.leftX.asUInt, 0.U)
    core.io.pad3_ly := RegNext(port3.analog.leftY.asUInt, 0.U)
    core.io.pad3_rx := RegNext(port3.analog.rightX.asUInt, 0.U)
    core.io.pad3_ry := RegNext(port3.analog.rightY.asUInt, 0.U)
    core.io.PadPortEnable4 := RegNext(port4.active, false.B)
    core.io.pad4_buttons := RegNext(portButtons(port4, false.B, false.B), 0.U)
    core.io.pad4_lx := RegNext(port4.analog.leftX.asUInt, 0.U)
    core.io.pad4_ly := RegNext(port4.analog.leftY.asUInt, 0.U)
    core.io.pad4_rx := RegNext(port4.analog.rightX.asUInt, 0.U)
    core.io.pad4_ry := RegNext(port4.analog.rightY.asUInt, 0.U)
  }
  core.io.PadPortAnalog := configReg.analog
  core.io.PadPortDS := configReg.dualShock
  core.io.multitap := multitapOn
  core.io.multitapDigital := multitapDigital
  core.io.multitapAnalog := multitapAnalog
  locally {
    val Seq(rumble1, rumble2, rumble3, rumble4) = io.input.rumble.get
    for ((out, raw) <- Seq(
      (rumble1, core.io.pad_rumble),
      (rumble2, core.io.pad2_rumble),
      (rumble3, core.io.pad3_rumble),
      (rumble4, core.io.pad4_rumble),
    )) {
      val reg = RegNext(raw, 0.U)
      out.strong := reg(15, 8)
      out.weak := reg(7, 0)
    }
  }

  //////////////////////////////////
  // Audio
  //////////////////////////////////
  // The SPU finishes a sample anywhere in its 768-cycle period (two in a row
  // when it has fallen behind); the DAC takes one every period, at the same
  // rate. The FIFO between them passes every sample on exactly once.
  io.audio.clock := mmcm.io.clockOuts(6)
  val audioSamples = Module(new RelatedClockFifo(new AudioV1.Sample, 32))
  audioSamples.io.writeClock := clock
  audioSamples.io.writeReset := reset.asBool
  audioSamples.io.enq.valid := core.io.sound_out_valid
  audioSamples.io.enq.bits.left := core.io.sound_out_left.asSInt
  audioSamples.io.enq.bits.right := core.io.sound_out_right.asSInt
  audioSamples.io.readClock := io.audio.clock
  audioSamples.io.readReset := withClock(io.audio.clock) { RegNext(RegNext(reset.asBool, true.B), true.B) }
  io.audio.sample <> audioSamples.io.deq

  //////////////////////////////////
  // Video
  //////////////////////////////////
  io.video.vblank := core.io.vblank
  core.io.isPal := RegNext(Mux(configReg.videoAuto, regionReg === PsxDisc.Region.Europe.U, configReg.pal), false.B)
  core.io.pal60 := false.B
  val scanout = withClockAndReset(io.video.clock, io.video.reset) { Module(new PsxScanout) }
  scanout.io.x := io.video.x
  scanout.io.y := io.video.y
  scanout.io.screenWidth := io.video.screenWidth
  scanout.io.columnMajor := io.video.columnMajor
  scanout.io.frameStart := io.video.frameStart
  io.video.data := scanout.io.data
  debugUnderruns := XpmCdcHandshake.continuous(io.video.clock, scanout.io.underruns)
  scanout.io.clk1x := clk1x
  scanout.io.crt := crtReg
  // The scanout shows copies of the display made line by line (see PsxFrameGrab).
  val grab = Module(new PsxFrameGrab)
  grab.io.vblank := core.io.vblank
  grab.io.hblank := core.io.hblank
  grab.io.display.base := 0.U
  grab.io.display.bob := false.B
  grab.io.display.field := 0.U
  // In 480-line modes, the field shown (VerRes and the field).
  grab.io.field := core.io.video_interlace
  grab.io.display.offsetX := core.io.DisplayOffsetX
  grab.io.display.offsetY := core.io.DisplayOffsetY
  grab.io.display.areaWidth := core.io.DisplayWidth
  grab.io.display.depth24 := core.io.colorDepth24
  scanout.io.params := grab.io.frame
  locally {
    // The TV picture: 240 (NTSC) / 288 (PAL) lines from line 16 / 19 of the
    // field (as the core counts for its DisplayOffsetY, which already skips
    // any display range above that), of which the vertical display range
    // shows VRAM. Twice the lines in 480-line modes, where the scanout
    // buffer takes 512 at most.
    val pal = core.io.video_isPal
    val doubled = core.io.DisplayHeight > 256.U
    val base = Mux(pal, 19.U(10.W), 16.U(10.W))
    val window = Mux(pal, 288.U(10.W), 240.U(10.W))
    val start = core.io.vDisplayRange(9, 0)
    val end = core.io.vDisplayRange(19, 10)
    val first = Mux(start > base, start, base)
    val last = Mux(end < base + window, end, base + window)
    val lines = Mux(last > first, last - first, 0.U)
    val rows = Mux(doubled, (lines << 1).min(512.U), lines)
    grab.io.display.areaHeight := RegNext(Mux(doubled, window << 1, window))
    grab.io.display.topRows := RegNext(Mux(doubled, (first - base) << 1, first - base))
    grab.io.display.rows := RegNext(rows)
    grab.io.display.disabled := RegNext(core.io.displayDisable || rows === 0.U)
    grab.io.skipLines := RegNext(Mux(start < base, base - start, 0.U))
    grab.io.doubled := RegNext(doubled)
  }
  val copies = Module(new RelatedClockFifo(new PsxMemory.LineCopy, 4))
  copies.io.writeClock := clock
  copies.io.writeReset := reset.asBool
  copies.io.enq <> grab.io.copy
  copies.io.readClock := clk3x
  copies.io.readReset := reset3x
  memory.io.copy <> copies.io.deq
  scanout.io.clk3x := clk3x
  scanout.io.reset3x := reset3x
  memory.io.display.request <> scanout.io.fetch
  scanout.io.word := memory.io.display.word

  //////////////////////////////////
  // Host commands
  //////////////////////////////////
  // The host writes a command and up to three arguments to the four words
  // and reads a result from word 0.
  val commandHostState = RegInit(CommandState.idle)
  val regCommandHost = Reg(Vec(4, UInt(32.W)))
  disc.io.commandWrite.valid := false.B
  disc.io.commandWrite.bits := DontCare
  commandInterface <> RegisterMap(
    addressWidth = 16,
    dataWidth = 32,
    entries =
      regCommandHost.zipWithIndex.map { case (reg, i) => (0x0000 + (4 * i) -> RegisterMap.Entry.rw(reg)) } ++
      // Core -> host request words (the disc reader's file requests); the
      // host writes its results into the first three
      disc.io.commandWords.zipWithIndex.map { case (word, i) => (0x1000 + (4 * i) -> RegisterMap.Entry(32,
        RegisterMap.ReadFn(_ => word),
        RegisterMap.WriteFn((write, data) => {
          when (write) {
            disc.io.commandWrite.valid := true.B
            disc.io.commandWrite.bits.index := i.U
            disc.io.commandWrite.bits.data := data
          }
        }))) }
  )
  val setupReady = regCoreSetup && memoryReady
  statusWire := Cat(0.U(5.W), regCoreReset, regCoreSetup, memoryReady)
  // FILE_READ_START waits for a save or load in progress (the firmware saves
  // a save state's file right after the request, see settings.json), for up
  // to 2^26 cycles (2 s, within the firmware's 5 s for the command).
  val readWait = RegInit(0.U(26.W))
  val holdRead = regCommandHost(0)(15, 0) === HostV0.CommandFileReadStart.U &&
    (stateRequest =/= 0.U || stateActive) && !readWait.andR
  when (!io.host.commandHost.request) {
    readWait := 0.U
  } .elsewhen (commandHostState === CommandState.idle && holdRead) {
    readWait := readWait + 1.U
  }
  io.host.commandHost.busy := commandHostState === CommandState.busy ||
    (io.host.commandHost.request && commandHostState === CommandState.idle && holdRead)
  io.host.commandHost.done := commandHostState === CommandState.done
  io.host.commandHost.error := commandHostState === CommandState.error
  when (io.host.commandHost.request) {
    when (commandHostState === CommandState.idle && !holdRead) {
      val command = regCommandHost(0)(15, 0)
      val fileId = regCommandHost(1)(15, 0)
      for (reg <- regCommandHost) {
        reg := 0.U
      }
      commandHostState := CommandState.done

      when (command === HostV0.CommandGetStatus.U) {
        when (setupReady) {
          regCommandHost(0) := Mux(regCoreReset, HostV0.StatusCoreHalt.U, HostV0.StatusCoreRun.U)
        } .otherwise {
          regCommandHost(0) := HostV0.StatusSetup.U
        }
      } .elsewhen (command === HostV0.CommandSetupComplete.U) {
        // No BIOS: nothing to run.
        when (biosLoaded.asUInt.orR) {
          regCoreSetup := true.B
        } .otherwise {
          commandHostState := CommandState.error
        }
      } .elsewhen (command === HostV0.CommandCoreRun.U) {
        regCoreReset := false.B
        coreRunPulse := true.B
      } .elsewhen (command === HostV0.CommandCoreHalt.U) {
        regCoreReset := true.B
      } .elsewhen (command === HostV0.CommandNotifyFocus.U) {
        regCoreFocus := regCommandHost(1)(0)
      } .elsewhen (command === HostV0.CommandFileWriteStart.U) {
        // Files go straight to their memory windows; the SDRAM must be up.
        when (!memoryReady) {
          commandHostState := CommandState.busy
        }
        for (slot <- 0 until SaveState.Slots) {
          when (fileId === (FileId.State1 + slot).U) {
            stateHeld(slot) := false.B
          }
        }
      } .elsewhen (command === HostV0.CommandFileWriteEnd.U) {
        val loaded = regCommandHost(2) =/= 0.U
        when (fileId === FileId.Disc.U) {
          discChanged := loaded
        }
        for (slot <- 0 until 3) {
          when (fileId === (FileId.BiosUs + slot).U) {
            biosLoaded(slot) := loaded
          }
        }
        for (slot <- 0 until 2) {
          when (fileId === (FileId.Card1 + slot).U) {
            cardLoaded(slot) := loaded
          }
        }
        for (slot <- 0 until SaveState.Slots) {
          when (fileId === (FileId.State1 + slot).U) {
            stateHeld(slot) := regCommandHost(2) === SaveState.Size.U
            stateSaved(slot) := false.B
            stateFileLoaded(slot) := regCommandHost(2) === SaveState.Size.U
          }
        }
      } .elsewhen (command === HostV0.CommandFileReadStart.U) {
        // Word 0: the bytes to save. With `regSkipUnchanged`, none for a
        // card the core has not written to, or a save-state slot it has not
        // saved into, since it was last saved; else all of a loaded card or
        // a held state, which the firmware would otherwise empty.
        for (slot <- 0 until 2) {
          when (fileId === (FileId.Card1 + slot).U && (cardWritten(slot) || !regSkipUnchanged && cardLoaded(slot))) {
            regCommandHost(0) := Card.Size.U
            cardSaving(slot) := true.B
          }
        }
        for (slot <- 0 until SaveState.Slots) {
          when (fileId === (FileId.State1 + slot).U && (stateSaved(slot) || !regSkipUnchanged && stateHeld(slot))) {
            regCommandHost(0) := SaveState.Size.U
            stateSaved(slot) := false.B
          }
        }
      } .elsewhen (command === HostV0.CommandFileReadEnd.U) {
      } .otherwise {
        commandHostState := CommandState.error
      }
    } .elsewhen (commandHostState === CommandState.busy) {
      when (memoryReady) {
        commandHostState := CommandState.done
      }
    }
  } .otherwise {
    commandHostState := CommandState.idle
  }
}
