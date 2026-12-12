# oCam

A small Android camera app for people who want the controls the phone usually hides:
a fully manual camera, RAW capture, and every lens individually selectable.

Built directly on Camera2 (CameraX does not expose this much of the sensor) with a
Jetpack Compose overlay.

## The interface

Every control is on screen at once. There are no menus, no sheets and nothing to open:
each parameter is a thin slider, and the slider is the setting.

```
  ISO  ────────────●──────────────   400
  SEC  ──────●────────────────────  1/60
```

**Nothing is automatic.** There is no auto mode to leave or return to: exposure, focus and
white balance are set, and the camera changes none of them between frames.

Two things happen once, so that starting from nothing is not a hunt. When a lens opens, the
meter is read a single time and its reading lands in the ISO and shutter sliders, and the
lens looks once and keeps the distance it finds. After that only you move them - a tap on
the frame is another single look, not a mode.

## What it does

**Every lens, listed separately.** Phones expose their extra lenses as *physical* cameras
behind one *logical* camera, so a normal app only ever sees "back" and "front". This app
lists the top level cameras and the physical sub-cameras, and opens whichever one you pick.
Each is labelled with its zoom factor relative to the default lens on that side, its
35mm-equivalent focal length and its camera id, plus whether it can shoot RAW.

| Control | What it is |
| --- | --- |
| ISO / SEC | sensitivity and shutter over the sensor's full reported range |
| FOCUS | distance from infinity to the lens minimum; tap the frame to look once, or `EYE` to follow one |
| WB | the camera's own lights - `TUN` `DAY` `SHD` - or `ADJ` to set it by hand |

There is no exposure compensation and no zebra: the first only biases a meter that is not
running, and the second measured the preview rather than the picture.

**White balance is the camera's, not this app's.** The named lights are handed to the
camera as its own fixed illuminants, because firmware knows what its sensor's channels do
under tungsten and an app converting a temperature into channel gains does not. A raw
sensor's green channel collects roughly twice what red and blue do, and by how much is a
property of that sensor: gains worked out from the illuminant alone come out near 1:1:1 and
leave every frame green. `ADJ` is the only one this app computes, and it computes it as a
shift away from the gains the camera itself reported for the light it was on.

**Straight lines.** A phone's wide lenses bend them, and the camera knows by how much: the
distortion correction block sits before the JPEG encoder and runs off the lens's own
coefficients. `UNDISTORT` in settings turns it on, which is the default, and asks for the
camera's best correction on the preview as well as on the shot - the viewfinder has to show
the picture that is about to be written. Note that the platform's FAST mode is not a lighter
version of the same result: it is defined as correction that costs no frame rate, and a
device is allowed to do nothing at all under that name, which is how a preview stays bent
while the JPEG comes out straight. Correction can cost frames; switching `UNDISTORT` off is
how to get them back.

It never touches RAW - a DNG is the sensor's own pixels, and the coefficients travel in the
file for a converter to apply. So a corrected JPEG and its DNG are the same photograph with
different geometry, on purpose.

**Tone.** `PROFILE` in settings chooses the curve the camera develops JPEG and HEIC with, on
lenses that take a curve at all. `STD` is the phone's own. The other two expose a stop darker
when the camera meters - an exposure set by hand stays where it was put - so a stop more of the
highlights survives, and hand the camera a curve for it. `WIDE` develops back to an ordinary
sRGB picture with that stop rolled off above white, so film simulations work as they always
did. `LOG` keeps the picture flat: `y = ln(1 + 40x) / ln(41)`, with `x` the sensor's linear
signal from nought to one, and scene light `2x`; middle grey lands at 0.41. A film simulation
is applied to the flat picture, so under `LOG` it has to be one made for log input. The preview
shows the same curve. It is still an 8-bit file, and the DNG is untouched.

Focus and metering rectangles move with it: those are read in the corrected coordinate space
while correction is on and the pre-correction one while it is off, so a tap lands where it
was aimed either way.

**Where and which way.** `GPS & COMPASS` writes the full pose of the camera into the
photograph: latitude, longitude and altitude from the location providers, and the direction
the lens was pointing - heading, elevation and roll - from the rotation vector, which fuses
magnetometer, accelerometer and gyroscope and is steadier than a compass alone.

The angles describe the lens, not the screen. They are taken from the rotation matrix rather
than from `getOrientation`, whose azimuth is the heading of the phone's top edge - and that
edge points at the sky exactly when the phone is held up to photograph something, where the
heading is both degenerate and jumpy. The matrix carries the device's axes into the world, so
the lens direction is its -z axis and the angles fall out of it in any posture. Heading is
corrected from magnetic to true north with the local declination when there is a fix to
compute it from, and says which one it used.

Where it lands differs by container, because of what each one can be written into: the camera
stamps the position into the JPEG and the HEIC itself, from the capture request, and
`DngCreator` writes it into the DNG. The angles go into the JPEG as `GPSImgDirection` plus a
`UserComment` line, and into the DNG as its description. A HEIC gets position only - nothing
here can reopen that container to add the rest.

It is off until asked for: the location prompt appears when the switch is turned on, not when
the app starts, and the sensors are listened to only while the camera is on screen. Switching
it off stops both the listening and the writing.

**Film simulation.** A `.cube` lookup table, chosen in settings, applied to the preview and to
the JPEG. `ADD` picks one through the file picker and copies it in; files dropped into
`Android/data/com.ocam/files/LUTs` by hand appear there too.

Without one the camera writes its frames straight into the view and this app never touches a
pixel. With one the camera draws into a texture instead, a fragment shader looks every pixel
up in the table as a 3D texture - which is what makes the interpolation between entries free,
since that is exactly what linear filtering on a 3D texture is - and the result goes to the
screen. The still goes through the same shader afterwards, in tiles, so a fifty megapixel
photograph neither exceeds the maximum texture size nor needs more copies of itself in memory
than necessary. Choosing a simulation reopens the lens, because it changes which surface the
camera draws into rather than a setting on it.

DNG is never graded: it is the sensor's own pixels, and a lookup table is a development
choice that belongs after them. Nor is HEIC - Android can decode one but offers no public way
to write one back, so a HEIC is saved exactly as the camera made it. If grading fails for any
reason, including running out of memory on a large still, the photograph is written ungraded
rather than not at all.

**Many frames, one picture.** The button beside the file format moves the shutter between
`ONE`, `HDR`, `VIDEO`, `PANO`, `PAINT`, `BULB`, `LONG`, `TRAIL` and `LAPSE`. In the last three a press starts taking frames at the ISO,
shutter, focus and white balance already set, and the picture being built replaces the live
frame while it happens.

| Mode | What stays | Ends |
| --- | --- | --- |
| `PAINT` | the brightest light each point has seen, with the colour that light had | on the shutter |
| `BULB` | every frame's light added, as on a sensor left open; a point that is full stays white and pales, and darkens nothing else. Frames start four stops under the meter | on the shutter |
| `LONG` | the average of every frame, which is what an ND filter would have gathered | after the time set in settings |
| `TRAIL` | as `PAINT`, ignoring more noise; set the shutter to 5 to 30 seconds | on the shutter |

A run starts by setting itself a goal. The first four frames are only timed: how long this phone
takes to read one and merge it. From that, and from the exposure metered when the shutter was
pressed, it chooses how often a frame comes, how long its shutter is open and at what ISO, and
those do not change until the run ends. A frame comes no more often than the sensor makes one at
that size, and no more often than one and a half times what a merge took, so that the phone keeps
up and stays cool. The shutter is then made as long as the frame, because light that falls between
two frames is a gap in a stroke or a break in a trail, and the ISO is lowered to match, so the
brightness is the metered one. `PAINT` takes frames as fast as the phone keeps up with, up to
fifteen a second; `LONG` lengthens them, up to half a second, until the ISO is at its lowest;
`TRAIL` takes frames of one to thirty seconds at four stops over the lowest ISO. In daylight the
lowest ISO is still too much for a shutter that fills the frame, so the shutter stays short and the
goal says `gaps`; in the dark the highest may not be enough, and the goal says how many stops under
it is. An ISO or a shutter set by hand is kept exactly, and only how often a frame comes is chosen.

The goal is shown under the counter for as long as the run lasts, as `goal 10 fps · 1/10 · ISO 400`.
A frame that arrives while the last one is still being merged is let go rather than queued, and if
more than one in fifty goes missing the line under the goal says what is being got instead. While
a run is going, ISO, shutter and frame time are fixed in every frame, focus is held, white balance
keeps what it had found, nothing follows a face or a point, and no value can be opened or changed;
whatever was on auto is handed back when it ends.

`HOLD` stops the light counting without ending the run, so someone can walk through the frame
unseen. `PAINT` and `TRAIL` also write an MP4 of the picture appearing. Going to the background
ends a run and writes what it has. Memory does not grow with the length of the run.

The result is a JPEG of up to 13 megapixels from the camera's processed frames, not a full size
file and not RAW: a sensor cannot deliver its full size fast enough to catch moving light, and
the frames have to be merged as quickly as they arrive. Nothing moves the phone's exposure, so
nothing corrects for movement either: these modes want a tripod.

**HDR.** In `HDR` a press takes three or five frames either side of the exposure set, by up to
three stops, moving the shutter first and the ISO only where the shutter runs out. They are blended
by exposure fusion: each part of the picture comes from the frames that exposed it well, through
Laplacian pyramids so no seam shows. The frames are not aligned, so a moving subject or a moving
phone shows as a ghost; hold still or use a tripod.

The result is a JPEG of up to 13 megapixels, from the same stream as the modes above. On Android 14
and later it is an Ultra HDR file where the frames found light brighter than the picture shows: a
screen with the range shows those parts brighter, and everything else sees an ordinary JPEG. That
gain treats the camera's frames as sRGB, so it is an estimate of the light rather than a measurement,
and it is not graded by the film simulation. `KEEP HDR FRAMES` also writes each exposure, ungraded.

**Video.** `VIDEO` records the preview's frame as an H.264 MP4 with sound, at 4K where the lens
keeps up with the frame rate and 1080p where it does not. Two values change: the shutter is an
angle, 11.25° to 360°, of which 180° is half of each frame, and `FPS` beside it sets 24, 25, 30, 50
or 60 frames a second. The time the angle comes to is shown beside the slider. Focus, ISO and white
balance stay as set or go on following, and can be changed while it records. The film simulation is
on the preview only; the file is not graded.

**Timelapse.** `LAPSE` takes one picture every interval, set with `EVERY`, and writes them as a
30 fps MP4. Its shutter is an angle too, of the interval: at 180° and two seconds, each picture is
the average of the light over one second, which is shown beside the slider.

**Panorama.** `PANO` leads the lens from one place to the next, as phones do. `KIND`, beside the
shutter speed, chooses between a cylinder and a sphere. Press the shutter with the lens near the
horizon: where it points then is where everything is counted from. A ring stays in the middle of the
frame and dots are drawn over the live picture where they are in the world, so they move as the
phone turns. Bring the ring onto a dot and hold still, and the frame is taken by itself; the dot
shrinks, the next ones appear, and the counter says how many of how many are done. An arrow from
the ring points to the nearest dot when none is in the frame, and a line under it says when the
phone is turned about its lens, off the horizon or still moving. A press of the shutter stops early
and keeps what there is.

A cylinder is one row of dots along the horizon, with a line across the picture where the horizon
is. Neighbours are four tenths of a frame apart, the first step picks the direction, and a full turn
ends it. The frames go to the app's cache and are stitched at the end, which takes a few seconds per
frame: they are laid on a cylinder, placed by the motion sensor and then lined up by comparing them,
and joined along the seam where they differ least, so that something moving past appears once. Where
a frame has too little in it to compare, such as clear sky, the sensor's word stands, and the app
says how many joins that was. The picture is cropped to the largest rectangle every point of which
was seen, and saved as a JPEG.

A sphere is rows of dots at several heights and one straight up and one straight down, as many as it
takes for this lens to see every direction with a quarter of each frame shared with its neighbours:
about thirty with a main camera, under twenty with a wide one, which is the lens to use, and
far too many with a tele. Any dot
beside one already taken can be next. At each, a bracket is taken as in `HDR`, with the number of
frames and the spread set there, and with focus, white balance, ISO and the middle shutter speed the
same for the whole sphere; a phone that moves during a bracket has it taken again. At the end each
bracket is turned back into light and laid onto a picture of the whole sphere, twice as wide as it
is high, with the first frame in the middle. Each frame goes where the motion sensor said the phone
was pointing and is then lined up against what is already there; frames with too little in them to
compare stay where the sensor put them, and the app says how many. There is no adjustment of all the
frames together, so things near the camera can double, and a tripod with the lens over its axis
helps more than anything else. Overlaps are averaged, each frame counting most in its middle.

What a sphere writes is `IMG_….hdr`, a Radiance file, which is what Blender and Unreal take for an
HDRI, and a tone mapped `IMG_….jpg` of it for review. The `.hdr` goes into `Pictures/oCam` beside
the JPEG where Android accepts that type there, and into `Download/oCam` where it does not; the app
says which. Its size comes from the lens and from the memory the phone gives the app, around 4000
by 2000 on most.

The light in the `.hdr` is linear and relative, not measured. A camera's frames are made for a
screen, so the curve they were encoded with is undone before a bracket is merged: sRGB's, which the
frames are asked for where the lens allows it, and assumed where it does not, in which case the app
says so. One is the light that just reached white at the exposure set; a lamp eight times as bright
is eight. Nothing calibrates that against real units, the colours are the camera's own after white
balance, and a light that is white even in the darkest frame of the bracket, the sun above all, is
recorded as dimmer than it was. It lights a scene and gives it reflections; it does not measure one.

Exposure, focus and white balance stay as set, so set them for the brightest part you mean to keep. It
turns one way only and does not close a full turn into a seamless loop, or carry the metadata for a
360 viewer. It does not go up and down, and it needs a lens on the back. The picture is limited by the
memory free when stitching starts, and is scaled down to fit rather than lost.

**Review.** The newest shot sits beside the shutter; a tap opens it, and a swipe goes to older ones.
Pinch or double tap enlarges, up to the 4096 pixels on the long side that a picture is loaded at, so
a 50 megapixel still stops short of its last pixel. Each shot shows its histogram, ISO, shutter and
aperture, from the file. RAW+JPEG counts as one shot and is deleted together, and `SHARE` sends the
JPEG. `DELETE` takes a second press and is final: there is no bin. Any shutter press goes back to
shooting. Android shows an app its own files without a permission, so none is asked for, and for the
same reason files from before a reinstall do not appear: `FILES` still opens the folder.

**QR codes.** `QR` on the focus column looks for a code in the preview, three times a second, on the
phone and with no network. It racks focus to the middle once as it turns on, and focus does not follow
after that, so tap a code that stays soft. The whole of what a code says is shown first and nothing
happens until a button is pressed. `OPEN` is offered for web links, email, phone numbers, SMS and map
positions, and everything else, like `intent:` or a WiFi code, can only be copied. A dark exposure or
a film simulation with little contrast makes a code harder to read, because the code is read from the
same picture you see.

**RAW.** The format button cycles JPEG → RAW → RAW+JPEG on lenses that support it. RAW is
written as DNG built from the exact capture result that produced the frame, so the black
level, colour matrices, noise profile and lens shading in the file match the shot. Files
land in `Pictures/oCam` through MediaStore, so no storage permission is needed and they
show up in the gallery immediately.

**A live readout** shows what the camera actually did - the ISO, shutter, aperture and
focus distance from the capture results, not just what was requested. Upright it sits above
the frame; on its side it moves onto the image, because there the frame is limited by height
and a strip above it would cost picture.

### Sensors that are not cameras

Probing every camera id also turns up things that are not photo cameras: depth and
infrared helpers, and sensors a manufacturer reserves for its own apps. On some
firmware, opening one of those does not fail cleanly - it takes the camera service
down until the phone is rebooted.

Two defences, because neither is enough alone:

- **Before opening.** How hard the test is depends on how the camera was found. One
  the system advertises is one the system means for apps, and is taken at its word
  unless it says outright that it is something else: `SYSTEM_CAMERA`, an infrared
  colour filter, no still output at all. One found only by probing ids has made no
  such claim, and that is where the depth and assist sensors live, so it also has to
  look like a photo camera before it is offered - a real focal length, no depth or
  motion-tracking role, and a largest image of at least 1.5 megapixels.
- **After opening.** The app writes down which lens it is about to open, and clears
  the note once the lens is running. A note still there at the next start means
  that lens is what went down. It is marked, never opened automatically, and takes
  a deliberate second tap from then on.

That second part is what makes this work on a phone nobody has tested: the device
teaches the app which of its cameras are real, one attempt at a time.

**And the last word is yours.** No rule read off metadata is right on every phone -
the one that hides a depth sensor here hides a macro lens there. Settings lists every
camera the phone answers for, with what is known about each: switch off the ones that
are not cameras and they leave the picker for good, and give the rest names that mean
something. A name replaces the zoom label on the button and in the readout.

### When a lens misbehaves

Long press the readout at the top of the screen. The app collects what the device
reports about every camera it can find - including the ids it probed and rejected,
each one's hardware level and capabilities, and which stream combination the open
lens actually granted - and offers it as text to copy. Paste that into a bug report;
it is the difference between a lens that is missing and a lens that refused.

## Requirements

- Android 10 (API 29) or newer
- Android Studio, or a JDK 17 and the Android SDK with platform 35

## Build

```
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

### Installing on a phone

CI builds the APK on every push and attaches it to a rolling `debug-latest`
prerelease, so the newest build is always at:

https://github.com/cyberhirsch/oCam/releases/download/debug-latest/oCam.apk

Open that on the phone and it downloads the APK directly - the repository is
public, so no login is involved. Allow "install unknown apps" for the browser
once, then tap the download to install.

To serve it from your own machine instead - useful with no internet, or to avoid
the round trip through GitHub - run this on any machine the phone can reach:

```
./tools/serve-apk.sh
```

It uses a local build if there is one, otherwise downloads the release with `gh`,
prints a QR code pointing at that machine's LAN address, and serves the file
until you stop it.

### Updating from inside the app

On launch, at most once a day, and from CHECK at the bottom of settings, the app
reads the public GitHub API for the `debug-latest` release and compares it with
its own `versionCode`. Newer builds are offered on the camera screen. Nothing is
downloaded until UPDATE is tapped, and nothing is installed until INSTALL is.
INSTALL waits for a shot, a run, a merge or a timer to end. Installing closes the
app and does not reopen it.

The download must be the same package, signed with the same certificate, and
newer than what is installed. Anything else is thrown away with the reason shown.

**The signing key.** A CI runner makes a new debug key each time, so builds 35, 36
and 37 carry three different certificates, and Android refuses an update signed
with a different key. `tools/make-signing-key.sh` makes one key and stores it as
the repository secrets `OCAM_KEYSTORE_BASE64`, `OCAM_KEYSTORE_PASSWORD` and
`OCAM_KEY_ALIAS`. Keep the keystore and password file it writes, outside the
repository. Without the secrets CI warns and carries on with a throwaway key.

**Moving to the key once.** A phone on an older build has to uninstall oCam once
and install a build signed with the new key. Uninstalling clears the app's
settings and the film simulations in its folder. Photographs stay.

**What Android allows:**

- The first install asks the owner to allow "Install unknown apps" for oCam.
- Android 10 and 11 always ask the owner to confirm an install.
- From Android 12, `setRequireUserAction(USER_ACTION_NOT_REQUIRED)` removes that
  confirmation when the app updates itself, holds `REQUEST_INSTALL_PACKAGES`,
  declares `UPDATE_PACKAGES_WITHOUT_USER_ACTION`, and the new build meets a target
  SDK floor that rises with each Android version (API 34 is needed on Android 16,
  API 35 on the version after it). oCam targets 35, so it will have to keep up.
- Google Play Protect is separate from all of that. On a test device with Play
  services (Android 16 emulator) it stopped both updates tried with "App scan
  recommended", whose choices are to send the APK to Google or, under More details,
  "Install without scanning". With Android's package verifier switched off there was
  no prompt at all.

## How it fits together

```
MainActivity        permission gate, orientation sensor, edge to edge shell
CameraViewModel     UI state, user actions, clamps settings to what a lens supports
camera/
  Lenses.kt         enumerates openable cameras, reads per lens capabilities
  CameraController  device + session + capture pipeline, on its own threads
  CaptureSettings   what the camera is being told to do, and the white balance shift
  (the merge stream and the run's start and end live here too)
sequence/
  FrameMerger       the running maximum and average; no Android in it, and tested
  ExposureFusion    the HDR blend and its gain map; no Android in it, and tested
  BracketRun        one bracket: frames in, one picture or Ultra HDR file out
  ImageAligner      lines two pictures up; no Android in it, and tested
  ShutterAngle      degrees to time and back, for video and timelapse; no Android in it, and tested
  Panorama          the cylinder, the seams and the canvas; no Android in it, and tested
  Sphere            directions, attitudes and where the targets go; no Android in it, and tested
  PanoramaGuide     which target is next and when the lens is on it; no Android in it, and tested
  Radiance          a bracket back into light, and light onto a screen; no Android in it, and tested
  SphereCanvas      frames laid onto the whole sphere and lined up there; no Android in it, and tested
  Rgbe              the .hdr file's bytes; no Android in it, and tested
  PanoramaRun       one panorama: frames to the cache target by target, a JPEG or an HDRI at the end
io/
  PhotoShots        files into shots; no Android in it, and tested
  PhotoLibrary      reads back and deletes what PhotoStore wrote
qr/
  Qr                reads a code, says what may be done with it; no Android in it, and tested
  RunGoal           how often a frame comes, its shutter and its ISO; no Android in it, and tested
  SequenceRun       one run: frames in, picture and video out, on the merge thread
  VideoWriter       the build-up video, through MediaCodec and MediaMuxer
io/PhotoStore       JPEG, DNG and MP4 writing through MediaStore
ui/                 Compose preview, the slider rows, lens picker
```

`CameraController` keeps all camera calls on one background thread and does image encoding
on a second, so the UI thread only ever sees state updates. Still capture goes straight to
the shot: with the exposure and the focus distance already set there is nothing to converge.
Only a lens that cannot be told one of them runs the lock-focus → precapture sequence first,
with a timeout that takes the picture anyway.

Preview, JPEG at full size and RAW at full size are configured as one session, which is a
stream combination the platform guarantees for RAW-capable devices as long as the preview
stays within 1080p - that bound is why the preview size is chosen the way it is.

Choosing a mode that merges frames rebuilds the session as preview plus one YUV stream, the
largest of at most 13 megapixels that runs at ten frames a second, falling back to 4K and 1080p
where a lens refuses it.

## Deliberate limits

- Portrait phones. The UI is locked to portrait and the preview assumes a portrait-natural
  device; photo rotation still follows how you hold the phone, via the orientation sensor.
- No flash, no zoom slider, no video recording, no gallery. Lens selection replaces digital
  zoom. The only video written is the build-up of a light painting or star trail.
- Physical sub-cameras that are not backward compatible (depth and IR helpers) are skipped -
  they cannot produce a preview.
- Some devices refuse to open a physical camera directly. The app retries briefly and then
  reports it rather than silently falling back to a different lens.
