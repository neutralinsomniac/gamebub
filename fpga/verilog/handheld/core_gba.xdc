########################################
# SDRAM interface timing (GBA core)
########################################
# The SDRAM runs at 4x the system clock (67.113 MHz, 14.900 ns) on MMCM
# output 1. Its clock pin carries MMCM output 4: the same clock delayed by
# +225 deg (9.313 ns), forwarded through an ODDR (`handheld_top/core/sdramClockOut`).
# The controller launches commands, address and write data on the rising edge
# of output 1, and captures read data on its FALLING edge (`readCaptureFalling`
# in HandheldGba), in a register placed in the IOB below so that the pin path
# does not move with placement.
#
# Chip budget (W9825G6KH-6 / PC133-class SDR SDRAM, conservative):
#   input setup 2.0 ns, input hold 1.0 ns, clock-to-data 6.0 ns, data hold 2.5 ns.
# Vivado's default edge relationship matches the intended capture edges:
#   - outputs launched at 0 ns are sampled at the chip edge (~9.31 ns + ODDR/OBUF),
#     giving > 2 ns setup and > 4 ns hold margin across corners;
#   - read data launched by the chip at edge 1 (24.21 ns + ODDR/OBUF, CL=2) is
#     captured at the falling edge (37.25 ns, nominal 13.04 ns later), giving
#     > 2 ns setup and > 5 ns hold margin across corners.
create_generated_clock -name sdram_clk_pin -source [get_pins handheld_top/core/sdramClockOut/inner/C] -divide_by 1 [get_ports sdram_clk]
set sdram_outputs [get_ports {sdram_a[*] sdram_bs[*] sdram_dq[*] sdram_cke[*] sdram_cs_n[*] sdram_cas_n sdram_ras_n sdram_we_n sdram_ldqm sdram_udqm}]
set_output_delay -clock sdram_clk_pin -max  2.0 $sdram_outputs
set_output_delay -clock sdram_clk_pin -min -1.0 $sdram_outputs
set_input_delay  -clock sdram_clk_pin -max  6.0 [get_ports {sdram_dq[*]}]
set_input_delay  -clock sdram_clk_pin -min  2.5 [get_ports {sdram_dq[*]}]
# Pack the falling-edge read capture registers into ILOGIC IOBs for a fixed pad-to-flop path.
set_property IOB TRUE [get_cells -hier -filter {NAME =~ *controller/dataIn_reg*}]
set_property SLEW FAST [get_ports {sdram_clk sdram_a[*] sdram_bs[*] sdram_dq[*] sdram_cke[*] sdram_cs_n[*] sdram_cas_n sdram_ras_n sdram_we_n sdram_ldqm sdram_udqm}]
