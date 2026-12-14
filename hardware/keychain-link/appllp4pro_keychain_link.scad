// Keychain end-link for the LOKMAT APPLLP 4 Pro (and any watch with spring-bar lugs)
// Replaces one half of the strap: a spring bar goes through the hole, the link
// sits between the lugs, and a keyring goes through the loop on top.
// The watch back (magnetic charging contacts) stays completely open.
// MEASURE YOUR WATCH FIRST and set the parameters below (calipers or a ruler).

/* [Measure these on your watch] */
lug_gap       = 22;    // inside distance between the two lugs (strap width), mm
bar_d         = 1.8;   // spring bar tube diameter (most 22 mm bars are 1.5-1.8)
case_dia      = 50;    // watch body diameter near the lugs, mm (listing: 50 x 56 x 17)
case_gap      = 1.0;   // clearance between link and watch body, mm

/* [Link shape] */
link_thick    = 4.5;   // thickness of the link (z)
link_depth    = 7;     // how far the link reaches out from the bar (y)
bar_inset     = 2.6;   // bar hole centre distance from the body-side face
side_clear    = 0.3;   // total side clearance inside the lugs
hole_clear    = 0.35;  // extra diameter for the spring bar hole
qr_notch      = true;  // notch underneath for a quick-release bar lever

/* [Keyring loop] */
loop_od       = 11;    // outer diameter of the loop
loop_id       = 5.5;   // hole for split ring / clasp
loop_thick    = 3.5;   // loop thickness (z)

$fn = 96;

w = lug_gap - side_clear;

module link_body() {
    difference() {
        hull() {
            // rounded block between the lugs
            for (x = [-w/2 + 1, w/2 - 1])
                translate([x, link_depth/2, 0]) 
                    resize([2, link_depth, link_thick]) cylinder(d = 2, h = 1);
            // taper towards the loop
            translate([0, link_depth + loop_od/2 - 1, (link_thick - loop_thick)/2])
                cylinder(d = loop_od, h = loop_thick);
        }
        // concave face so the link follows the round watch body
        translate([0, -case_dia/2 + bar_inset - bar_d/2 - case_gap, -1])
            cylinder(d = case_dia, h = link_thick + 2, $fn = 240);
    }
}

difference() {
    link_body();
    // spring bar hole, across the full width
    translate([0, bar_inset, link_thick/2])
        rotate([0, 90, 0]) cylinder(d = bar_d + hole_clear, h = w + 2, center = true);
    // keyring hole
    translate([0, link_depth + loop_od/2 - 1, -1])
        cylinder(d = loop_id, h = link_thick + 2);
    // quick-release lever notch (underside, centred)
    if (qr_notch)
        translate([-3, bar_inset - 1.2, -0.01]) cube([6, 2.4, link_thick/2 - 0.3]);
}
