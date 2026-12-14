# Garage sensor enclosure

A box for the ESP32-S3 DevKitC-1 on its 83 × 83 mm GPIO expansion board,
with the BME280 module screwed to the outside of the front wall.

![preview](preview.png)

## Print

| File | Orientation |
|---|---|
| `base.stl` | open side up |
| `lid.stl` | flat side down, lip up |

- **PETG or ASA**, not PLA: it lives in a hot Arizona garage.
- 0.2 mm layers, about 20 % infill, 3 perimeters (solid screw posts).
- No supports needed.

## Hardware

- 4 × M3 × 6–8 mm self-tapping screws: expansion board to the standoffs.
- 4 × M3 × 8 mm self-tapping screws: lid to the corner posts.
- 2 × M3 × 8 mm self-tapping screws + small washers: BME280 to the front wall
  (its holes are 4 mm).

## Front wall (seen from outside, left to right)

1. BME280: header slot (the labelled side and header go against the wall, the
   pins come through into the box; the sensor chip faces out) and two standoffs.
2. UART USB-C opening, for reflashing.
3. DC jack hole (12 mm) for the 7.5 V supply's 5.5 × 2.1 mm plug.

`front-template.pdf` is the front face at 1:1: print it at 100 % to check
the openings against the board before printing the box.

## Changing it

All sizes are named at the top of `garage-enclosure.scad`
([OpenSCAD](https://openscad.org), free). After a change:

```
openscad -D 'part="base"' -o base.stl garage-enclosure.scad
openscad -D 'part="lid"'  -o lid.stl  garage-enclosure.scad
```
