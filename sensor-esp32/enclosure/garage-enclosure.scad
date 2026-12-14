// Enclosure for the AZ garage sensor: ESP32-S3 DevKitC-1 on an 83 x 83 mm
// GPIO expansion board. The BME280 module screws to the OUTSIDE of the front
// wall on two 1 mm standoffs, chip facing out; its 6-pin header pokes
// through a slot so the wires connect inside the box.
//
// Plain box, no lugs or ears outside: the lid screws into corner posts inside
// the box. It sits on a shelf (no wall-mount holes). Vented on the three walls
// without ports; the port wall stays solid.
//
// Units: mm. Print in PETG or ASA (PLA softens in a hot Arizona garage).
// Export one part at a time, e.g.
//   openscad -D 'part="base"' -o base.stl garage-enclosure.scad
// part = "base" | "lid" | "all" (preview layout)

part = "all";

// ---- Measured -------------------------------------------------------------
board       = 83;     // expansion board, square
hole_pitch  = 76.2;   // mounting holes, square pattern (3")
inner_h     = 35;     // cavity: floor -> underside of the lid (5 mm standoffs + DevKit + ESP32)

// ---- Still to measure (placeholders) --------------------------------------
board_t     = 1.6;    // board thickness

// Ports. edge = "front" | "back" | "left" | "right" (seen from above, front = -Y).
// offset = along that edge to the port centre (DC and USB: from the right corner
// as you face the front; BME280: from the left corner).
// z = port centre height above the board's top surface.
// DC jack: measured 11 mm from the board edge, pin centre 5.5 mm above the board bottom.
// Same side as the UART USB-C and the RST/BOOT buttons (the front wall here);
// offset measured from the RIGHT corner as you face that side. Round hole for the plug body.
// Positions are +/-2 mm, so the holes are oversized to suit.
dc_edge     = "front"; dc_offset  = 11;   dc_z  = 5.5 - board_t; dc_d = 12;  // plug grip size unknown: aim ~1.5 mm over it
// UART USB-C: measured 35 mm from the same (right) corner, centre 12 mm above the board bottom.
usb_edge    = "front"; usb_offset = 35;   usb_z = 12 - board_t; usb_w = 16; usb_h = 11;

// BME280 module (GY-BME280): measured 15 mm wide, two 4 mm holes 10 mm apart
// along the edge opposite the 6-pin header. Labelled side (header block + long
// pins) against the wall, header through the slot; the chip faces outwards.
bme_offset  = 18;     // module centre, from the LEFT corner (left of the USB-C opening)
bme_pins_z  = 30;     // header row height, from the bottom of the box
bme_hole_to_pins = 8; // measured: centre of the holes -> centre of the header row
bme_hole_pitch = 10;
bme_gap     = 1;      // standoffs: just clears the solder joints (chip faces out)
bme_slot    = [17.5, 3.5]; // header slot (6 x 2.54 mm header + tolerance)

// ---- Design choices -------------------------------------------------------
wall        = 2.4;
floor_t     = 2.4;
post_r      = 3.5;    // lid-screw posts in the inside corners
clear       = 6.5;    // gap around the board, so the posts clear its corners
standoff_h  = 5;
standoff_d  = 7;
screw_hole  = 2.8;    // M3 self-tapping into plastic (4.0 for heat-set inserts)
screw_clear = 3.4;    // M3 clearance in the lid
lid_t       = 2;
lip_h       = 3;
fit         = 0.3;    // lid lip clearance
slot_w      = 2;
slot_pitch  = 5;
vent_walls  = ["back", "left", "right"];

$fn = 40;

inner   = board + 2*clear;                    // 96
outer   = inner + 2*wall;                     // 100.8
body_h  = floor_t + inner_h;
board_z = floor_t + standoff_h + board_t;     // board top surface
posts   = [for (x = [post_r, inner - post_r], y = [post_r, inner - post_r]) [x, y]];
holes   = [for (x = [0, 1], y = [0, 1])
              [clear + (board - hole_pitch)/2 + x*hole_pitch,
               clear + (board - hole_pitch)/2 + y*hole_pitch]];

// A corner post: a round post filled out to the corner it stands in.
module post2d(c, grow = 0) {
    hull() {
        translate(c) circle(r = post_r + grow);
        translate([c[0] < inner/2 ? -1 : inner + 1 - post_r - grow,
                   c[1] < inner/2 ? -1 : inner + 1 - post_r - grow])
            square(post_r + grow);
    }
}

// Place a cutout on a wall. u = position along the wall from the inner corner.
module on_wall(edge, u, z) {
    if (edge == "front") translate([u, -wall/2, z])           children();
    if (edge == "back")  translate([u, inner + wall/2, z])    children();
    if (edge == "left")  translate([-wall/2, u, z])           rotate(90) children();
    if (edge == "right") translate([inner + wall/2, u, z])    rotate(90) children();
}

module rect_cut(w, h) cube([w, wall*3, h], center = true);

module vents(edge) {
    n = floor((inner - 30) / slot_pitch);
    for (i = [0 : n-1], z = [floor_t + 1, body_h - 13]) {
        u = 15 + slot_pitch/2 + i*slot_pitch;
        on_wall(edge, u, z + 5) rect_cut(slot_w, 10);
    }
}

module base() {
    difference() {
        union() {
            difference() {
                translate([-wall, -wall, 0]) cube([outer, outer, body_h]);
                translate([0, 0, floor_t]) cube([inner, inner, body_h]);
            }
            for (c = posts) linear_extrude(body_h) post2d(c);
            for (h = holes) translate([h[0], h[1], 0]) cylinder(d = standoff_d, h = floor_t + standoff_h);
            // BME280 standoffs on the outside of the front wall
            for (dx = [-bme_hole_pitch/2, bme_hole_pitch/2])
                translate([clear + bme_offset + dx, -wall + 0.01, bme_pins_z - bme_hole_to_pins])
                    rotate([90, 0, 0]) cylinder(d = 6, h = bme_gap);
        }
        for (h = holes) translate([h[0], h[1], 1]) cylinder(d = screw_hole, h = body_h);
        for (c = posts) translate([c[0], c[1], body_h - 12]) cylinder(d = screw_hole, h = 13);
        // ports
        on_wall(dc_edge,  clear + board - dc_offset,  board_z + dc_z)
            rotate([90, 0, 0]) cylinder(d = dc_d, h = wall*3, center = true);
        on_wall(usb_edge, clear + board - usb_offset, board_z + usb_z) rect_cut(usb_w, usb_h);
        // BME280: header slot, and screw holes through wall + standoffs
        on_wall("front", clear + bme_offset, bme_pins_z) rect_cut(bme_slot[0], bme_slot[1]);
        for (dx = [-bme_hole_pitch/2, bme_hole_pitch/2])
            on_wall("front", clear + bme_offset + dx, bme_pins_z - bme_hole_to_pins)
                rotate([90, 0, 0]) cylinder(d = screw_hole, h = wall + 2*bme_gap + 2, center = true);
        for (e = vent_walls) vents(e);
    }
}

module lid() {
    difference() {
        union() {
            translate([-wall, -wall, 0]) cube([outer, outer, lid_t]);
            // lip that sits just inside the walls, notched around the corner posts
            translate([0, 0, lid_t - 0.5]) linear_extrude(lip_h + 0.5) difference() {
                translate([fit, fit]) square(inner - 2*fit);
                translate([fit + 1.6, fit + 1.6]) square(inner - 2*fit - 3.2);
                for (c = posts) post2d(c, fit + 0.2);
            }
        }
        for (c = posts) translate([c[0], c[1], -1]) cylinder(d = screw_clear, h = lid_t + 2);
        // vent slots
        for (i = [0 : floor((inner - 30) / slot_pitch)])
            translate([15 + i*slot_pitch, 20, -1]) cube([slot_w, inner - 40, lid_t + 2]);
    }
}

if (part == "base")    base();
if (part == "lid")     lid();
if (part == "all") {
    base();
    translate([outer + 15, 0, 0]) lid();
}
