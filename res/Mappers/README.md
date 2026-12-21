# Mapper files

Every `*.mapper` file in this folder describes one cartridge board: which mapper number(s) it answers to, what
memory it carries, and what its registers do. The emulator reads the folder when it starts and looks again each
time a ROM is loaded, so a file can be added or edited while the emulator is running. When a `.nes` file asks
for a mapper number that isn't built into the emulator, the matching file here runs it.

* The boards built into the emulator (NROM, MMC1, UxROM, CNROM, MMC3, MMC5, ... - the full list is in the
  "Unsupported mapper" message) always use the built-in code. A file claiming one of those numbers is ignored.
* A file with a mistake in it is reported on the console at start-up, in **Tools > Mapper Files...**, and in the
  error box when a ROM needs that board. The message names the file and line.
* Other files in this folder (like this one) are left alone.

`Rainbow.mapper` (Broke Studio's Rainbow board, mapper 682) is a complete, large example.

## A small example

A board with a 16K PRG bank switched by any write to `$8000-$FFFF`, the last bank fixed at `$C000`, 8K of CHR
and an IRQ that fires a number of CPU cycles after `$6000` is written:

```
mapper 999
name "Example board"

prg_ram 8K              // PRG RAM to give the cartridge when the ROM header doesn't say
chr_ram 8K              // CHR RAM to give it when it has no CHR ROM and the header doesn't say

var bank;               // registers: plain integers, all 0 at power-on unless given a value
var timer;

func update() {
    map_cpu($8000, 16K, prg_rom, bank * 16K);
    map_cpu($C000, 16K, prg_rom, size(prg_rom) - 16K);
}

on reset {                              // power-on
    map_cpu($6000, 8K, prg_ram, 0);
    map_ppu($0000, 8K, chr, 0);
    mirroring(header_mirroring);
    update();
}

on cpu_write $8000..$FFFF (addr, value) {
    bank = value & 15;
    update();
}

on cpu_write $6000 (addr, value) {      // also lands in PRG RAM, which is mapped there
    timer = value * 16;
    irq(0);
}

on cpu_clock {                          // once per CPU cycle
    if (timer > 0) {
        timer--;
        if (timer == 0) irq(1);
    }
}
```

## The file

A file starts with `mapper <number>` (several numbers may be listed, separated by commas), followed by
declarations in any order. Comments are `// ...` and `/* ... */`.

| Declaration | Meaning |
| --- | --- |
| `name "text"` | The board name shown by the emulator. |
| `prg_ram <size>` | PRG RAM size used when the ROM header doesn't give one (default 0). A NES 2.0 header always wins. |
| `chr_ram <size>` | CHR RAM size used when the cartridge has no CHR ROM and the header gives no size (default 8K). |
| `ram name[<size>]` | An extra RAM chip on the board. Cleared at power-on, kept in savestates. |
| `const NAME = value` | A named constant. |
| `var name`, `var name = value` | A register. Reset to its initial value (0 if none) at power-on. |
| `var name[<length>]`, `var name[4] = {1, 2, 3, 4}` | An array of registers. |
| `func name(a, b) { ... }` | A function (up to 4 parameters). May be used before it is defined. |
| `on <event> ... { ... }` | Code the emulator runs when something happens on the cartridge connector (below). |

Everything a file declares with `var` is saved in savestates automatically and is listed in the board section of
Precise Tracing.

### Numbers

`123` decimal, `$7F` or `0x7F` hexadecimal, `%1010` binary. `K` and `M` multiply by 1024 and 1048576: `8K`, `1M`.
All values are 32-bit integers; a comparison gives 1 or 0. Dividing by zero gives 0.

### Memory chips

| Name | Chip |
| --- | --- |
| `prg_rom` | PRG ROM from the `.nes` file |
| `prg_ram` | PRG RAM (work/save RAM) |
| `chr` | The cartridge's CHR memory, whichever kind it has: CHR ROM, or CHR RAM when there is no CHR ROM |
| `chr_rom` | CHR ROM only (empty if the cartridge has none) |
| `chr_ram` | CHR RAM only (a NES 2.0 header can give a cartridge CHR RAM next to its CHR ROM) |
| `ciram` | The console's own nametable RAM (2K used, 4K available for four-screen boards) |
| anything declared with `ram` | The board's extra RAM |

`size(chip)` is a chip's size in bytes. `chip[index]` reads or writes one byte; the index wraps around the chip's
size, like address lines that aren't connected. A chip's name on its own is a value that can be stored in a
variable and passed to the functions below (`var c = sel ? chr_ram : chr_rom;`).

### Mapping memory

Most of what a board does is decide which part of which chip appears where. The script describes that with page
tables, and the emulator then serves every read and write from them without running any script:

| Function | Effect |
| --- | --- |
| `map_cpu(addr, length, chip, offset)` | CPU addresses `addr .. addr+length-1` show `chip` starting at `offset`. An offset past the end of the chip wraps. ROM is mapped read-only and RAM writable; a fifth argument of 0 or 1 forces read-only or writable. |
| `unmap_cpu(addr, length)` | Nothing answers there (open bus). |
| `map_ppu(addr, length, chip, offset)` | The same for the PPU: `$0000-$1FFF` are the pattern tables, `$2000-$2FFF` the four nametables. |
| `unmap_ppu(addr, length)` | |
| `mirroring(mode)` | Shorthand that maps the four nametables onto `ciram`: `horizontal`, `vertical`, `single0`, `single1`, `four_screen`, or `header_mirroring` (what the ROM header asks for). |

Addresses and lengths are multiples of 256. CPU mappings can cover `$4000-$FFFF`. At power-on nothing is mapped
except the nametables, which follow the ROM header; `on reset` sets up the rest. Mapping a chip the cartridge
doesn't have (size 0) leaves the range unmapped.

### Events

| Event | Runs | Parameters |
| --- | --- | --- |
| `on reset` | At power-on, after variables and RAM are cleared. | |
| `on soft_reset` | When the Reset button is pressed. Without it the board keeps its state across a reset. | |
| `on cpu_read <range>` | Before the CPU reads an address in the range. | `addr` |
| `on cpu_write <range>` | After the CPU writes an address in the range (the byte has already gone into whatever writable memory is mapped there). | `addr`, `value` |
| `on ppu_read <range>` | Before the PPU reads from the cartridge (`$0000-$2FFF`). The range is optional. | `addr` |
| `on ppu_write <range>` | After the PPU writes to the cartridge. | `addr`, `value` |
| `on ppu_reg_write` | When the CPU writes a PPU register (`addr` is `$2000`-`$2007`); the cartridge connector carries these. | `addr`, `value` |
| `on cpu_clock` | Once per CPU cycle. | |
| `on ppu_a12` | When PPU address line A12 changes level (`level` is 1 or 0), for MMC3-style scanline counters. | `level` |

A range is one address (`$4011`) or `first..last` (`$8000..$FFFF`). CPU ranges may reach below `$4020`, into the
console's own register area, for boards that answer there. Several handlers for the same event may have different
ranges. The parameter list can be left out or used to rename the parameters.

What a read handler returns decides what the CPU or PPU sees:

* `return value;` - that byte.
* `return open_bus;` - nothing drives the bus.
* `return mapped;`, a plain `return;`, or reaching the end - the handler has no opinion: the mapped memory answers.

`on ppu_read` and `on cpu_clock` run millions of times a second; keep the common path through them short.

Debug windows (memory viewer, tracing) read through the same handlers, but anything a handler tries to change
during such a read is discarded, so looking at a register never disturbs it.

### Other functions

| Function | Effect |
| --- | --- |
| `irq(level)` | Asserts (non-zero) or releases (0) the board's IRQ line. |
| `audio(level)` | Sets the board's expansion audio output, held until the next call. 65536 is the full range of the console's own audio; one 2A03 pulse channel at full volume is about 9800. |
| `peek(chip, index)`, `poke(chip, index, value)` | Like `chip[index]`, with the chip chosen at run time. Writing to ROM is allowed (flash boards); the original contents return at power-on. |
| `fill(chip, start, count, value)` | Sets a run of bytes. |
| `cpu_mapped(addr)`, `ppu_mapped(addr)` | The byte the page tables give at an address, bypassing handlers. |
| `cpu_chip(addr)`, `cpu_offset(addr)` | Which chip is mapped at a CPU address (-1 if none) and the offset inside it. |
| `ppu_chip(addr)`, `ppu_offset(addr)` | The same for a PPU address. |
| `esp_send(chip, offset)` | Gives the board's Wi-Fi chip the message stored at `chip[offset]`: a length byte followed by that many bytes (command, then data). |
| `esp_receive(chip, offset)` | Copies the Wi-Fi chip's next message (same layout) to `chip[offset]` and returns 1, or returns 0 if it has none. |
| `esp_available()` | 1 while the Wi-Fi chip has a message waiting. |
| `min(a, b)`, `max(a, b)` | |
| `log("text", a, b, ...)` | Prints a line on the console, for debugging a file. |

The Wi-Fi chip is the Rainbow board's ESP, speaking the Rainbow Net protocol. The emulator plays the chip; the
script only supplies the board's registers around it (see `$4190`-`$4194` in `Rainbow.mapper`). Whether it may go
online is the user's choice under **Tools > Wi-Fi**: by default the emulator asks before a game reaches any
server, and with Wi-Fi disabled there the three functions do nothing and return 0.

Other values: `mapper_id`, `submapper` and `battery` from the ROM header, `true`, `false`.

### Statements

C-like, every simple statement ending in `;`:

```
var x = 5;                          // local variable
x = x + 1;   x += 2;   x++;         // = += -= *= /= %= &= |= ^= <<= >>= >>>= ++ --
regs[i] = value;   fpga[addr] = 0;
if (a && !b) { ... } else { ... }
while (n < 8) { ... }
for (var i = 0; i < 4; i++) { ... }
switch (addr) {
    case $4100: ...                 // no fall-through: a case ends where the next one starts
    case $4101, $4103: ...
    case $4110..$411F: ...          // a range of values
    default: ...
}
return value;   break;   continue;
```

Operators, loosest first: `?:`, `||`, `&&`, `|`, `^`, `&`, `== !=`, `< <= > >=`, `<< >> >>>`, `+ -`, `* / %`,
then unary `- ~ !`.

A script that misbehaves while running (an array index out of range, a loop that never ends) doesn't stop the
emulator: the handler is abandoned, and the first such error is printed on the console and shown at the top of the
board section in Precise Tracing.
