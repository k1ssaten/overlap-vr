# From a stereo pair to a station list

One view shows one station in both eyes at one head pose. The headset fits the
PC list as a rigid body. The PC can use motion to choose the [order](protocol.md).

**P** marks a physical dimension. **M** marks a measurement. Other numbers
are design limits or priors. In particular, the spread
and uncertainty limits can each block completion. Units are m, s, degrees and
full-image pixels unless specified. SD means standard deviation.

| Step | Decision | Failure mode |
|---|---|---|
| Sample | `PoseTrack` uses gaps ≤0.05 and speeds at ±0.012. Stretch 1624 × 1232 rows by 1601/1232. Start from the design projection. Estimate optics, mounting, readout times and right minus left exposure time from room tracks. | A timing error during a turn changes range. M `cameraTiming` reports residuals after the fit. |
| Calibrate | The online fit uses up to 16 stereo pairs. The final fit can use up to 48. Reserve one track in five for validation. Use the full camera covariance from a previous visit with added drift variance. Rebuild the rays before the guide accepts the result. | With insufficient translation, use only supported corrections for this visit and report the design uncertainty. An incompatible projection ends the attempt with retry instructions. |
| Find | Take the best 4 scores ≥0.4. Use 8 of 11 rays and P radius 50.8 mm. Use the nominal radius for initial range. Require 0.4–9 and two crops ≥24 pixels wide and high. | Wrong size can exclude a case. |
| Group | `Place` accepts directions within 3.5°. Merge separate frames below mean squared error 2 on both sides, in units of 0.6° and 0.25 log range. Keep 14 views per place and at most 40 places. Keep the higher score within 0.15 s. When the set is full, prefer low motion and short range for views less than 0.1 m apart. Sum positive score excess over 0.3. | One station can split or two can merge. |
| Check | `Judge` checks up to two places per batch. Require score sum >0.2, interval >0.3 s and speed <0.5 rad/s. For a known station generation, require age <0.1 s. Otherwise use the best eligible view in the batch. Clear means spread <0.6 **crop** pixels. Stop at 2 clear without misses or 8 decisions (3 after a fit). | Reject a place if misses outnumber clear views by at least two. Ignore misses if the size is confirmed and at least two views are clear. To retry without the outline check, require at least 40 detections and two places with valid geometry and sums >1.2. More than 8 s must have elapsed since the second place first appeared. |
| Correct | `Stereo` needs score ≥0.6, speed ≤0.5 rad/s, correlation >0.8 within ±18/±5 pixels and horizontal error ≤16. Use 9 matches with median deviation ≤2. Scale needs 6–24 matches, 0.5–2.5% and >3 SD. Limit roll to ±0.005 rad. Restart on scale change or shifts >3 horizontal or >2 vertical. Allow 40 looks at 1.5× tolerance for a saved correction. | M relative scale differed by about 1% on another unit. Depth can change in all views. |
| Match | Start after 5 detections and two accepted sums >1.2. `Placements` tries 10 places above 0.6. Allow spacing error 35% or 0.1 + 6% for precise centres. Add cases within 4° and 0.4 log range (0.08 + 0.02 × range if precise). With at least three centres, check the starting tilt against triangulation. Exclude one range that misses by more than 0.35 m when the other centres agree. Require two supports >0.9. Combine orders within 0.35 per station. Prefer maximum count, weakest support above half the best and facing within 70°. Try 6 orders. | A stale list can exclude the correct pair. |
| Fit | Require depth ≥0.3 and image/crop margins 10/4. Read 40 points per eye in 96 × 96. `Solver` SDs are 0.7° world tilt, 3°/0.8° body yaw/tilt, 0.15 edge bias, 0.75 mean disparity and 0.05°/2 mm head pose. Fit three time-dependent disparity terms to account for headset flex. Drop costs above 4 × median + 40 if ≥3 views remain. | Shared bias can survive rejection. |
| Rank | Sample 4 views per station. Keep the fitted tilt when reading the full set. Three or more independent centres can guide the crops. The fit still uses the rigid list. A generation change needs >1 score improvement. Multiply cost per view by 8 and add 40 below 6 views. At gap <12 wait for different places, ≥4 close rivals or <8 views with a rival. | A fifth tied order exceeds the link limit. |
| Update | Keep 14 views. Space new views by ≥0.2. Recheck halves after 1.5 and orders after 3 (15 after 4 confident checks). Restart after 5 failed fits or at <0.25 m/s when >0.7 and >20% closer to all observed stations. | Old views can hold back a better fit. |
| Accept | `Acceptance` requires a current fit, 8 views each of two stations, spread <1.2, alternate halves <0.3° and <20 mm apart and horizontal SD <30 mm at the head. Among stations with ≥4 views require horizontal span >0.5 and either span ≥¼ of combined ranges or lateral travel ≥0.3. | Short spans amplify depth error. |
| Check the list | Reject same-direction body yaw >2° each and >9°/√n mean, or pair difference >9√2°. Reject spacing error ≥0.1 together with slope change ≥0.7° and independent change >0.5° in the same direction. | One moved station can rotate the room. |
| Check tilt | Allow 2° world and 2.6° body tilt (1.7× for trials, 1.3× for the winner). Above normal limits require margin ≥12 and hand error plus 2 horizontal SDs <60 mm. A pair requires slope >3 SD and agreement of both bodies. With at least three stations, require non-collinear triangulated centres and at most one excessive body tilt. Gravity adjusts the free turn about the pair with a 0.15° level prior. | Hands can move with both centres fixed. |
| Finish | `Eyes` needs 5 good updates within 4 mm. `Guide` needs two full bars and 10 views each, or 8 for a steady pair with margin ≥12 and independent centres <30 mm away. Lock when the outline starts to fill. Allow gaps of 0.8 s until the outline is complete and 2.5 s after that. Initially require 0.6 m of lateral head movement without verified camera calibration or 0.3 m with it. The required span starts to decrease after 5 s of sweep time. It reaches zero at 13 s. Moving can defer completion by 6 or 8. Without a list, each full bar needs at least 4 views below 0.5 rad/s. A late list uses 3 stored-view updates and the raw checks. A change in the direction of gravity can trigger a new fit with the same pictures. | Read `Live.report()` if full bars persist. |

The hand error estimate includes camera uncertainty and disparity drift. It
compares the first and last half of each sweep and accounts for rotation
about the line between two stations. The alignment does not change when
the worker saves the device profile after the cameras close.

<details>
<summary>Crop, cache and guide limits</summary>

- Crop half width is 0.115 × focal length / range + 34 pixels (+14 right).
  The two eyes each have 40 samples. Use (1.4 × spread / zoom + 0.05) × 2√(40/12)
  for the fit. Refresh a reading after 1.2 mm of movement or a rotation
  component above 0.006. Read up to 5 old views in an update plus any
  additional mandatory views. A missing crop does not count.
- A short sweep spans at most 5 s. Protect both ends from 80% of 0.3 m.
  A new view of another station more than 0.8 s later can complete the bar
  of an independently verified station with 8 views.
- An opening below 30° can prompt a move to the middle until 50°. A range
  above 3.3 m with opening below 90° and variance above 30²/2 mm² can prompt
  an approach. Allow 6 s to start and 8 s after each gain above 4°. At the
  wall use 40 mm over 1.2 s and variance 30²/6 mm². After 20 s without
  progress give advice. After 40 s the guide can report the fit SD for a
  deliberate choice. Elapsed time cannot make a fit pass.

</details>
