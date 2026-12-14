// opencharm charging dock + travel clip for the LOKMAT APPLLP 4 Pro
//
// Why the stock charger drops out: the magnetic head is tiny and light, the cable
// acts as a lever on it, and nothing locates the watch except the magnet. Any tug
// on the cable or bump on the desk rocks the head and lifts a pin for a moment,
// which is enough to drop USB data (adb, updates) even if charging resumes.
//
// This file keeps the stock head (so the pins are guaranteed to match) but takes
// every job away from the magnet except "make contact":
//   * the head is press-fit into a pocket and can't move or tilt,
//   * the cable runs through a zig-zag strain relief so tugs never reach the head,
//   * the watch drops into a lead-in cup and gravity holds it on the pins,
//   * a raise of a few tenths of a mm pre-loads the pogo pins,
//   * slots for the lugs key the watch so it only goes in the right way round.
//
// part = "dock"  heavy desk dock (put 4 coins or M8 nuts in the base pockets)
// part = "clip"  pocket travel clip: snaps around the watch body and clamps the head
//                to the back, so it charges from a power bank in a bag without dropping
// part = "both"  both, side by side, for a preview
//
// MEASURE YOUR CHARGER HEAD AND WATCH and set the values below (calipers).

part = "both";      // [dock, clip, both]

/* [Watch] */
case_dia      = 50;    // watch body diameter, mm (listing: 50 x 56 x 17)
case_h        = 17;    // watch body thickness, mm
lug_span      = 31;    // outside width across the two lugs, mm
lug_reach     = 4;     // how far the lugs stick out past the round body, mm
back_flat_dia = 36;    // diameter of the flat part of the caseback around the pins
fit_clear     = 0.6;   // radial clearance around the body

/* [Stock magnetic charger head] */
head_shape    = "rect"; // [rect, round]
head_w        = 24;    // head length across, mm (rect)
head_d        = 11;    // head width, mm (rect) -- or diameter if round
head_h        = 6.5;   // head height, pins excluded, mm
head_offset   = 0;     // pin centre offset from watch centre, along the lug axis, mm
head_clear    = 0.15;  // press-fit clearance per side (0.1 tight .. 0.25 loose)
preload       = 0.3;   // head sits this much proud of the cup floor to pre-load pins
cable_d       = 3.6;   // cable diameter just behind the head, mm
cable_exit    = 90;    // direction the cable leaves the head: 0 = along lugs, 90 = across

/* [Dock] */
tilt          = 18;    // backward tilt of the watch face, degrees (0 = flat)
cup_depth     = 9;     // how deep the watch sits in the cup, mm
wall          = 3;     // cup wall thickness
lead_in       = 2.5;   // chamfer at the cup mouth so the watch self-centres
base_w        = 78;
base_d        = 74;
base_h        = 6;
weight_pockets = true; // 4 pockets in the underside for coins / M8 nuts
weight_dia    = 24.5;  // US quarter = 24.3, 1 euro = 23.3, M8 nut ~ 14.4 across corners
weight_h      = 4;
feet          = true;  // recesses for 8 mm stick-on rubber feet

/* [Travel clip] */
clip_wall     = 2.4;   // arc wall thickness (TPU 95A best, PETG works)
clip_ring_h   = 6;     // how far the arcs reach up the watch side
clip_squeeze  = 0.5;   // arcs are this much under the body radius, so they grip

$fn = 120;
e = 0.01;

R  = case_dia/2 + fit_clear;
hw = head_shape == "round" ? head_d : head_w;
hd = head_d;

// ---------------------------------------------------------------- shared pieces

module head_cutout(extra_h = 0) {
    // pocket for the stock head, open at the top (pins up)
    translate([head_offset, 0, -head_h - extra_h])
    if (head_shape == "round")
        cylinder(d = hd + 2*head_clear, h = head_h + extra_h + e);
    else
        translate([-(hw + 2*head_clear)/2, -(hd + 2*head_clear)/2, 0])
            cube([hw + 2*head_clear, hd + 2*head_clear, head_h + extra_h + e]);
}

module cable_path(len = 60) {
    // channel from the head to the outside, cable_d wide, open at the bottom
    translate([head_offset, 0, -head_h/2]) rotate([0, 0, cable_exit])
        translate([0, -cable_d/2 - 0.2, -head_h/2 - 1])
            cube([len, cable_d + 0.4, head_h/2 + 1 + cable_d/2]);
}

module lug_slots(depth) {
    // keyed slots for the lugs / keychain link at both ends of the cup
    for (s = [-1, 1])
        translate([s * (R + lug_reach/2 + 2), 0, depth/2])
            cube([lug_reach + 4 + 2*R*0.25, lug_span + 1.5, depth + 2*e], center = true);
}

// ---------------------------------------------------------------- dock

module cup_cavity() {
    // everything removed from the cup, local frame: cup floor at z = 0
    translate([0, 0, preload]) cylinder(r = R, h = cup_depth + 1);
    translate([0, 0, preload + cup_depth - lead_in])
        cylinder(r1 = R, r2 = R + lead_in, h = lead_in + e);
    // relief for the domed caseback outside the flat area
    translate([0, 0, preload - 0.8]) cylinder(r1 = back_flat_dia/2, r2 = R, h = 0.8 + e);
    // lugs and the keychain link
    translate([0, 0, preload]) lug_slots(cup_depth + 1);
    // stock head, raised by `preload` so the pins are pushed into the watch
    translate([0, 0, preload]) head_cutout();
    // cable channel, long enough to break out through the pedestal
    translate([0, 0, preload]) cable_path(R + wall + 40);
    // finger notch on the front to lift the watch out
    translate([0, -R - wall, cup_depth*0.6 + preload]) rotate([0, 90, 0])
        cylinder(r = cup_depth*0.55, h = 22, center = true);
    // push-out hole under the head, all the way through the pedestal
    translate([head_offset, 0, -head_h - 80]) cylinder(d = 5, h = 81);
}

module strain_relief(len = 24) {
    // zig-zag posts the cable weaves through; tugs stop here, not at the head
    p = 3.2; gap = cable_d * 0.85; // slightly undersized so the cable is gripped
    for (i = [0 : 2])
        translate([(i - 1) * (len/3), (i % 2 == 0 ? 1 : -1) * (gap/2 + p/2), 0])
            cylinder(d = p, h = cable_d + 2.5, $fn = 32);
}

module dock() {
    cup_lift = (R + wall) * sin(tilt) + head_h + 3 + base_h;
    difference() {
        union() {
            translate([-base_w/2, -base_d/2, 0]) rounded_box(base_w, base_d, base_h, 6);
            hull() {
                translate([-base_w/2 + 8, -base_d/2 + 8, 0]) rounded_box(base_w - 16, base_d - 16, base_h, 6);
                translate([0, 0, cup_lift]) rotate([tilt, 0, 0])
                    translate([0, 0, -head_h - 3]) cylinder(r = R + wall, h = head_h + 3 + cup_depth);
            }
            // strain relief on the base where the cable comes down the back
            translate([0, base_d/2 - 7, base_h - e]) rotate([0, 0, 90]) strain_relief();
        }
        translate([0, 0, cup_lift]) rotate([tilt, 0, 0]) cup_cavity();
        // groove down the back of the base for the cable
        translate([-cable_d/2 - 0.2, base_d/2 - 18, base_h - cable_d*0.6])
            cube([cable_d + 0.4, 20, cable_d]);
        if (weight_pockets)
            for (x = [-1, 1], y = [-1, 1])
                translate([x * (base_w/2 - weight_dia/2 - 5), y * (base_d/2 - weight_dia/2 - 5), -e])
                    cylinder(d = weight_dia, h = weight_h);
        if (feet)
            for (x = [-1, 1], y = [-1, 1])
                translate([x * (base_w/2 - 6), y * (base_d/2 - 6), -e]) cylinder(d = 8.6, h = 0.8);
    }
}

// ---------------------------------------------------------------- travel clip

module clip() {
    // Two arcs that grip the lower part of the watch body (print in TPU, or PETG),
    // joined by a bridge across the back that holds the stock head on the pins.
    // The lug slots split the ring, so each arc springs inward onto the body.
    floor_t = 2.0;
    bh = head_h + floor_t;
    difference() {
        union() {
            translate([0, 0, preload]) cylinder(r = R - clip_squeeze + clip_wall, h = clip_ring_h);
            translate([0, 0, -bh + preload])
                hull() for (s = [-1, 1])
                    translate([s * (R - hd/2 - 3), 0, 0]) cylinder(d = hd + 8, h = bh + e, $fn = 48);
            translate([0, 0, -bh + preload]) cylinder(r = R - clip_squeeze + clip_wall, h = bh + e);
        }
        translate([0, 0, preload]) cylinder(r = R - clip_squeeze, h = clip_ring_h + 1);
        // small lead-in so it pushes on easily
        translate([0, 0, preload + clip_ring_h - 1])
            cylinder(r1 = R - clip_squeeze, r2 = R - clip_squeeze + 1, h = 1 + e);
        translate([0, 0, preload]) lug_slots(clip_ring_h + 1);
        translate([0, 0, preload]) head_cutout();
        translate([0, 0, preload]) cable_path(R + 20);
        translate([0, 0, preload - 0.8]) cylinder(r1 = back_flat_dia/2, r2 = R, h = 0.8 + e);
        // weight / material saving windows in the floor, clear of the head
        for (s = [-1, 1]) translate([0, s * (hd/2 + 3 + 6), -bh + preload - e])
            cylinder(r = 6, h = bh + 1);
    }
}

// ---------------------------------------------------------------- utils

module rounded_box(w, d, h, r) {
    hull() for (x = [r, w - r], y = [r, d - r]) translate([x, y, 0]) cylinder(r = r, h = h, $fn = 40);
}

if (part == "dock") dock();
else if (part == "clip") translate([0, 0, head_h + 2]) clip();
else {
    dock();
    translate([base_w/2 + R + 20, 0, head_h + 2]) clip();
}
