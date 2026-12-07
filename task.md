# Tasks

## Updating from GitHub: still open

- Make the signing key (`tools/make-signing-key.sh`), then move the phone to it. That one move needs
  an uninstall, which clears the app's settings and the film simulations in its own folder. Until
  the key is in place every CI build still has its own key and no update can be installed.
- Test on a phone: an update end to end over real GitHub with the stable key, whether Play Protect
  asks on every update there as it did on the emulator, and how this phone's maker treats an app
  updating itself.
- Test with a real run: INSTALL held back during a run, a merge and a timer. The rule is unit tested
  and the shutter guard is written, but neither was driven on a device.
- Not built: resuming a broken download, reopening the app after an update, a background check.

## Recommended order

| # | Status | Step | Why first | Rough effort |
|---|--------|------|-----------|--------------|
| 1 | Done, not yet tested on a phone (`5b9a1b1`) | Shooting aids | Fast results, no new engine needed | 1 week |
| 2 | Done, not yet tested on a phone (`7ebf549`) | Engine + light painting, long exposure, star trails | No alignment needed on a tripod, and the most impressive result | 2–3 weeks |
| 3 | Done, not yet tested on a phone (`f5ee5bd`) | Bracketing → HDR fusion → Ultra HDR | Reuses the engine | 1–2 weeks |
| 4 | Done, not yet tested on a phone (`5b309bd`) | Focus stacking | Manual focus is already native | 1 week |
| 5 | Done, not yet tested on a phone (`5b309bd`) | Panorama | Biggest single feature; motion-sensor seeding cuts the work | 3–4 weeks |
| 6 | Open | Align and merge: night mode, super-resolution | The hardest maths; benefits from everything above | 4+ weeks |
| 7 | Open | Own RAW development | The end goal | Open-ended |

## Step 2: still open

- Test on a phone: frame rate at full merge size, HOLD, the turned picture on screen in all four
  rotations, the front camera, the build-up video's orientation, a run ended by leaving the app.
- Not built: glowing tail that fades, full size final frame, handheld alignment (step 6).
- Star trails have no gap filling. Frames run back to back, so a gap should be far under a pixel;
  check this on a real night sky.

## Step 3: still open

- Test on a phone: whether fused pictures look right, memory at 13 megapixels with five frames,
  whether the file still shows as Ultra HDR once its EXIF is written, how a gallery shows the gain,
  and how long the merge takes.
- Not built: RAW brackets, a full size merge, alignment of the frames (step 6), ghost removal, a
  gain map on a film simulation's own colours, Ultra HDR below Android 14.

## Step 4: still open

- Test on a phone: whether the lens reports arriving at each distance or every frame waits the full
  0.7 seconds, whether alignment follows this lens's breathing, memory at 13 megapixels (about 240 MB
  at the peak, by calculation), seconds per frame, and halos at the edges of near subjects.
- Not built: picking the near and far ends by tapping, keeping the frames to merge elsewhere, RAW or
  full size stacks.
- Alignment is tested on made up pictures with a known change of size. Real frames also differ in
  blur, which is what the fit has to see through.

## Step 5: still open

- Test on a phone, first of all: that a sweep in each direction lands the right way round, in portrait
  and in landscape. The signs of the sensor's seed are worked out, not measured, and if one is wrong
  every join falls back on a wrong guess or fails.
- Then: whether the focal length the lens reports is right (a wrong one shows as bent lines and joins
  that drift), seam quality with vignetting and with moving people, stitching time and memory for a
  full turn, and how well a gallery copes with a very wide JPEG.
- Not built: closing a full turn into a loop, vertical sweeps, panorama metadata for 360 viewers, a live
  guide on screen (only a slow down note), multi-band blending, per-frame brightness matching (an
  exposure is fixed for a sweep, but a camera's own tone curve may still vary).
- A film simulation on a very large panorama may not fit in memory, in which case it is saved ungraded.

## Outside the roadmap: the cinema monitor screen (A6)

Built, unit tests pass, not yet tested on a phone. Values across the top of the picture (lens, shutter,
iris, ISO, white balance, focus), each opening a strip of presets; the mode and a running timecode in
the middle; histogram and meter in the bottom corners; a tool row or column round a red shutter;
every mode one tap away in a tab bar, with Settings as the last tab. Upright and on its side. Upright
that makes nine tabs of about 40 dp each on a narrow phone.

- The volume keys: up takes a photo, down records (starts and stops the mode's run). A photo cannot
  be taken while a run's mode is chosen, so each key first moves to its own kind of mode and the next
  press shoots. Settings also offer SHUTTER (either key) and OFF. A ring and a red dot at the screen's
  edge mark the two keys; they assume the keys are on the phone's right edge, 30% of the way down.
- AUTO at the end of every scale. ISO and shutter both on AUTO is the camera's own meter. One of them
  on AUTO is walked towards mid grey by this app's meter, since the camera sets both or neither.
  White balance AUTO is the camera's. Focus AUTO follows an eye, or the frame where no face is found.
- A tap puts focus on that patch and follows it as the camera moves: the patch is looked for in the
  small copy of the frame five times a second, and the focus region is moved to it. A finger held
  on the frame meters there and keeps that exposure until AUTO is tapped again.
- A flashlight beside the format, and a front or back switch under the lens that goes to the lens
  last used on that side (remembered until the app closes).
- Test on a phone, first: whether one value on AUTO settles or swings, whether the followed patch
  holds in a pan and on a moving subject, whether continuous focus obeys the region on this lens,
  whether the exposure lock reads the held area, the torch with each lens, and where this phone's
  volume keys really are.
- A run takes AUTO off for as long as it lasts and puts exposure back afterwards; focus stays manual.
- Test on a phone: the layout on a tall and a short screen, with a cutout, in both landscape turns;
  that the run label clears the values; that the preset strips scroll to the chosen value; how
  long a mode change to and from Photo takes, which is what the photo and record keys wait on.
- Lost from the old screen: the live readout of what the camera actually did (only the settings are
  shown now), and the lens details and film simulation name under it. The diagnostics report is a
  long press on the timecode.
- Not built: the volume keys' place on screen in landscape, where the rocker is on the top edge one
  way round and the bottom the other.

## Outside the roadmap: timelapse with motion blur

Built in part, unit tested, not yet tested on a phone: the mode LAPSE, with an interval (1 to 60 s)
and a blur (one frame, or 25, 50 or 100% of the interval) in Settings. Each picture averages the frames
of its blur, at the ISO and shutter set, and the pictures are written as a 30 fps MP4. Not built yet:
choosing the way to gather by the meter, below, and the smooth change between them.

One picture every interval, written as a video at the end. Each picture is a LONG exposure in its own
right, so it carries the blur a real long shutter would give.

- Blur target: half of each interval (2 s interval, 1 s of light), the timelapse equivalent of a 180°
  shutter. Interval and blur length are settings; the interval is a good use for the volume keys.
- Chosen by the meter, per picture:
  - Dark: one exposure, up to the longest the lens reports (often only 0.5–1 s for an app like this).
  - Dim: several frames each close to 360° (exposure near the frame duration), averaged.
  - Bright: many short frames averaged over the blur length. Slow things (clouds, crowds, shadows) blur
    smoothly; fast ones (cars, birds) come out as a row of faint copies, because a phone cannot get a
    long exposure in sun without a real ND.
- Average as the frames arrive, as LONG does already; never record and keep a video to average later.
- Expose each frame so nothing clips: averaging cannot bring back a highlight clipped in every frame.
- Change between the three ways smoothly, or the video steps in brightness and blur at dusk.
- To check on a phone: battery and heat over an hour with the camera running all the time, whether
  exposure can reach the frame duration on this sensor, flicker under mains lights.

### Later: optical flow to fill the gaps in bright light

Between two short frames, find where each pixel moved (dense optical flow) and smear it along that
path, or warp in-between frames, before averaging. Fills the gaps so fast movers blur like a true
360° shutter.

- Fails at the edges of things passing in front of others (halos, tearing), on sky, glass, smoke and
  reflections, on anything moving more than about a tenth of the frame between samples, and on
  flickering lights.
- Cost: flow at about 480 px (DIS flow, a few ms a pair on a phone CPU), scaled up, blur applied at full
  size. Or fewer samples a second (4–8) with flow filling wider gaps, at more risk of artefacts.
- [ImageAligner.kt](app/src/main/java/com/ocam/sequence/ImageAligner.kt) finds one shift per frame
  only; per-pixel flow is new code, and on the GPU it needs OpenGL or Vulkan compute.
- Ship plain averaging first, then add this as a "smooth motion" option if the copies show on real
  footage.

### Related: LONG as a fake ND

- Set the shutter close to the frame duration by itself, so frames join up without gaps.
- Warn when frames clip.

## Outside the roadmap: review and QR codes

Written, unit tested, not yet tested on a phone.

- Test review on a phone: that the thumbnail updates after each kind of shot, swiping against pinching,
  double tap, a DNG with no JPEG, a very wide panorama, sharing, deleting RAW+JPEG, memory with neighbours
  loaded, and how Ultra HDR looks (it is shown as plain SDR here).
- Test QR on a phone: reading distance, how much the read-back slows the preview, with a film simulation
  on, in landscape where the sample may be stretched, and the front camera.
- Not built: 100% zoom on stills past 4096 pixels, a bin for deleted shots, shots from before a reinstall,
  joining a WiFi network, barcodes other than QR, marking the code on the preview, making a QR code for a
  photo.

## Outside the roadmap: editing in review

Written, unit tested (the maths only), not yet tested on a phone.

- Pictures: EDIT in review opens crop (free, 1:1, 4:3, 3:2, 16:9), rotate, level, six light and colour
  sliders and five looks. SAVE COPY writes `<name>_edit_<time>.jpg`; the original is never changed.
- Clips now show in review and play there. TRIM sets IN and OUT and writes `<name>_trim_<time>.mp4`
  without encoding again, so the start lands on the key frame at or before IN.
- Test on a phone: dragging crop corners against the pager, a RAW with no JPEG, a 50 megapixel still
  (edited from at most 24 megapixels), the copy's EXIF, clip playback in both orientations, a trimmed
  HEVC or 10-bit clip, and a clip named after a picture.
- Not built: undo steps, editing a clip's picture (crop, light), exact-frame cuts, HEIC or RAW output.

## Outside the roadmap: LUTr looks in review

Written, unit tested (the lookup maths only), not yet tested on a phone or against the live site.

- LUTR in photo review: swipe up or down on the picture to go through LUTr's looks, shown on that
  picture. FILM, GRADES and FAVORITES pick the set. FAVORITE keeps the cube in the LUT folder, CAMERA
  makes it the camera's look (kept first), APPLY writes `<name>_lut_<time>.jpg`.
- Only looks made for a finished Rec.709 or sRGB picture are offered (732 of 1170); log-camera looks
  are left out. A Rec.709-input look is applied without the small gamma step the site does.
- The swipe preview uses LUTr's 8-bit 33-cubed atlas; FAVORITE, CAMERA and APPLY fetch the full cube.
- Test on a phone: the first catalog fetch (2.1 MB), swiping up and down against the pager and pinch,
  offline with and without favorites, APPLY on a large still, two looks with the same title.
- Not built: search or tags, thumbnails of several looks at once, a slim catalog on the LUTr side,
  licence text shown beyond its short name, looks on clips.

## Issues reported from the phone

Collected as they come in; none fixed yet.

- A tap on the picture that only closes a menu (a value strip, a tool) also sets a focus point. It
  should close the menu and nothing else.

## Outside the roadmap: video in place of the focus stack

Not yet tried on a phone.

- STACK is gone, with FocusStack and StackRun. VIDEO takes its place: MediaRecorder on a surface of
  its own in the session, H.264 with AAC sound, 4K or 1080p by what the lens does at the frame rate.
- In VIDEO the shutter is an angle of the frame and FPS sets 24 to 60. In LAPSE the shutter is an
  angle of the interval, shown in seconds as well, and EVERY sets the interval. LAPSE BLUR is gone.
- The film simulation is not in the video file. Baking it in needs the recorder fed from LutPipeline.
- In LAPSE the sensor's own shutter keeps what it was set to in another mode; it has no control there.
- White balance is one slider with DAY, TUN and AUTO. SHD and the drag on the frame (ADJ, and with
  it tint) are no longer reachable.
- Focus peaking is gone. Settings fill the screen and have tabs.

## Outside the roadmap: guided panoramas, and a sphere that writes an HDRI

Not yet tried on a phone: the emulator's camera has no manual sensor, so PANO does not start there.
What is tested is the arithmetic; what only compiles is everything that touches the camera, the
motion sensor, the screen and MediaStore.

- PANO has a KIND beside the shutter speed: CYL or SPHERE, kept in the settings. The free sweep and
  its trigger are gone. A ring in the middle, dots in the world, an arrow to the nearest dot, a
  horizon line for the cylinder, hints for roll, tilt and movement, and "n of m" in the label.
- The dots are drawn from the game rotation vector at the screen's own rate; the run looks at the
  same reading once per preview frame. The 10 Hz reading the other modes stamp files from is as it was.
- A frame is taken when the ring is within 2.5 degrees of a dot, the phone is within 5 degrees of
  level and has been still for a fifth of a second. Each target's frames are a burst of their own to
  the merge stream; the preview is no longer copied frame by frame during a panorama.
- Cylinder: targets 0.4 of a frame apart, either direction, stitched by PanoramaStitcher as before.
- Sphere: rows worked out from the lens and checked to cover every direction with 15% of each frame
  held back. A bracket per target (frames and spread from HDR's settings), kept in the cache at the
  resolution of the output. White balance is locked for the run, in both kinds.
- Output: Radiance .hdr, equirectangular, and a tone mapped JPEG. The .hdr is tried in Pictures/oCam
  and falls back to Download/oCam. In review the .hdr shows as a second file of the shot, which it
  cannot draw.
- Test on a phone, first of all: that the dots move the right way as the phone turns, upright and on
  its side, and that a dot sits still on the thing it was first drawn over. The mapping from the
  sensor's axes to the screen and to the frame is worked out, not measured.
- Then: whether MediaStore keeps the .hdr in Pictures or sends it to Download; whether the lens takes
  the sRGB tone curve (the app says when it does not) and what Blender makes of the brightness;
  whether a bracket burst beside the running preview arrives whole and how long the preview stalls;
  whether "the phone moved" comes up too often out of the hand; time and memory to lay on thirty
  brackets; the seam at the back of the sphere and the poles.
- Not built: adjusting all frames together, closing the loop of a cylinder, leaving the tripod or
  the photographer out of the nadir, 360 metadata on the JPEG, a film simulation on the sphere's
  JPEG, picking up a run again after leaving the app.

## Outside the roadmap: a goal for PAINT, LONG and TRAIL, and everything locked during a run

Not yet tried on a phone. The goal's arithmetic is tested; the measuring, the requests and the
locking only compile.

- A run times four frames (the first does not count), then sets a frame period, a shutter and an ISO
  and keeps them: `sequence/RunGoal.kt`. The period is at least the sensor's own at the merge size and
  one and a half times the measured merge. Values set by hand are kept; only the pace is chosen.
- The merge size itself is not changed when the phone is slow; the frames come less often instead.
  A smaller merge stream needs a new session and is not built.
- Frames that pile up behind a merge are dropped (the newest is taken) and counted from the frames'
  own times. The build-up video writes a frame no more often than four times what one costs.
- Locked in every request of a run: ISO, shutter, frame duration, focus distance, AWB lock, face
  detection off, stabiliser off. The view model refuses setting changes, lens changes, looks and
  options until the run ends, in PANO too, and the value strips do not open.
- LAPSE froze the app when it finished because the last, half gathered picture was announced after
  the run had said it was over; the screen then waited for a run that no longer existed, with the
  shutter, review and every value held. A run now says nothing once it is finishing. Found by
  reading, not reproduced: it needs a timelapse stopped while a picture is being gathered.
- Test on a phone: what the goal comes to on the 16 mm lens at 3280x2464 and whether the preview
  and the phone stay cool at it; that the first frames after the goal is set are not the measuring
  ones (dark or bright flash in a light painting); that AWB lock holds on this camera; that the
  shutter really fills the frame at the goal's frame duration; LAPSE stopped mid-picture.
- A timelapse has no goal of its own: its sensor shutter stays what it was, now locked.
