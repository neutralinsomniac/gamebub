package lib.video

import chisel3._
import chisel3.simulator.EphemeralSimulator._
import org.scalatest.freespec.AnyFreeSpec

class WhitePointFixSpec extends AnyFreeSpec {
  private val expectedGains = Seq(
    (256, 256, 256), // 0: None
    (256, 196, 180), // 1: D75
    (256, 208, 184), // 2: Custom 1
    (256, 203, 191), // 3: Custom 2
  )

  private def expected(v: Int, num: Int): Int = (v * num + 128) >> 8

  "WhitePointFix scales every 8-bit channel value accurately in all modes" in {
    simulate(new WhitePointFix) { dut =>
      for (((gr, gg, gb), mode) <- expectedGains.zipWithIndex) {
        dut.io.mode.poke(mode.U)
        for (v <- 0 to 255) {
          dut.io.in.r.poke(v.U)
          dut.io.in.g.poke(v.U)
          dut.io.in.b.poke(v.U)
          dut.clock.step()
          assert(dut.io.out.r.peek().litValue == expected(v, gr), s"mode=$mode r=$v")
          assert(dut.io.out.g.peek().litValue == expected(v, gg), s"mode=$mode g=$v")
          assert(dut.io.out.b.peek().litValue == expected(v, gb), s"mode=$mode b=$v")
        }
      }
    }
  }
}
