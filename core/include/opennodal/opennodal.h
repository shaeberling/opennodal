/*
 * OpenNodal stitching core — the whole binding surface.
 *
 * Kotlin reaches this through JNI on Android and cinterop on iOS; the desktop
 * CLI calls it directly. Everything is plain C so both bindings stay tiny.
 *
 * Conventions (see docs/SESSION-FORMAT.md for the long version):
 *  - World frame: right-handed, Z up (gravity is -Z), X/Y horizontal with an
 *    arbitrary yaw (Android GAME_ROTATION_VECTOR, iOS xArbitraryCorrectedZVertical).
 *  - Device frame: X right, Y up, Z out of the screen, phone in its natural
 *    portrait orientation (the Android and iOS sensor convention).
 *  - Quaternions are world_from_device, stored (w, x, y, z).
 *  - Frames are upright portrait images; the back camera looks along device -Z.
 *    Camera frame (OpenCV): x right, y down, z forward = device (X, -Y, -Z).
 *  - Angles are degrees at this boundary.
 */
#ifndef OPENNODAL_H
#define OPENNODAL_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define OS_OK 0
#define OS_ERR_ARGS -1
#define OS_ERR_IO -2
#define OS_ERR_SESSION -3
#define OS_ERR_CANCELLED -4
#define OS_ERR_INTERNAL -5
#define OS_ERR_TOO_FEW_FRAMES -6

/** Version string of the core, e.g. "0.1.0". */
const char* os_version(void);

/* ------------------------------------------------------------------------ */
/* Capture planning                                                          */
/* ------------------------------------------------------------------------ */

typedef struct {
  double yaw_deg;    /* azimuth of the optical axis, clockwise from world +Y seen from above (+90 = +X), [-180, 180) */
  double pitch_deg;  /* elevation of the optical axis, +90 = zenith */
  int row;           /* 0 = zenith row, increasing downwards */
  int index_in_row;
} os_target;

/**
 * Computes capture targets for a camera with the given portrait FOV.
 * hfov/vfov are the full horizontal/vertical FOV of the upright portrait image.
 * overlap is the fraction (0.3 = 30 %). zenith_shots and nadir_shots are 0..2.
 * Writes at most max_out targets and returns how many the plan has (which may
 * exceed max_out; call again with a bigger buffer). Order: zenith row first,
 * then rows top to bottom, then nadir, each row by increasing yaw.
 */
int os_plan_targets(double hfov_deg, double vfov_deg, double overlap,
                    int zenith_shots, int nadir_shots,
                    os_target* out, int max_out);

/**
 * The plan new sessions record as session.json plan.version. Version 1 sized
 * each row for overlap at its centre; version 2 at its edge towards the
 * horizon, where tilted frames are narrowest (more shots in tilted rows).
 */
#define OS_PLAN_VERSION 2

/** os_plan_targets for a given plan version (a session keeps the plan it was captured with). */
int os_plan_targets_v(int version, double hfov_deg, double vfov_deg, double overlap,
                      int zenith_shots, int nadir_shots, os_target* out, int max_out);

/* ------------------------------------------------------------------------ */
/* Stitching                                                                 */
/* ------------------------------------------------------------------------ */

typedef struct {
  int output_width;       /* equirectangular width; height = width / 2. 0 = 8192 */
  int preview;            /* 1 = fast preview: low resolution, Voronoi seams, fewer bands */
  int recenter_yaw;       /* 1 = rotate so the first horizon frame faces the image centre */
  int use_imu_prior;      /* 1 = use the recorded orientations (normal); 0 = images only */
  int seam_mode;          /* 0 = graph cut (default), 1 = Voronoi (distance transform) */
  int photometric;        /* 1 = vignetting + exposure/colour gain compensation */
  int blend_bands;        /* multi-band levels; 0 = automatic */
  int pole_blend;         /* 1 = blend caps beyond +-60 deg in a polar projection */
  int fill_nadir;         /* 1 = inpaint the uncovered nadir hole */
  int jpeg_quality;       /* 0 = 92 */
  int num_threads;        /* 0 = all cores */
  int max_registration_pixels; /* 0 = 1.2 MP */
  const char* software;   /* written as CaptureSoftware/StitchingSoftware; NULL = "OpenNodal <ver>" */
  const char* debug_dir;  /* NULL, or a directory for intermediate images */
  int reuse_alignment;    /* 1 = reuse <session>/alignment.json from an earlier stitch of the
                             same frames (e.g. the preview), skipping registration (default 1) */
  int deghost;            /* 1 = parallax correction: optical flow between overlapping frames
                             moves them to meet at the seams (default 1) */
  int high_quality;       /* 1 = slower, more care with parallax: repeating texture resolved,
                             each frame's correction spread across the frame instead of ramped
                             at the seam, then seams cut again on the corrected frames and what
                             is left corrected too (default 0; ignored for previews) */
} os_stitch_options;

/** Fills opts with the defaults described above. */
void os_default_stitch_options(os_stitch_options* opts);

/**
 * Progress callback: fraction in [0, 1] over the whole stitch and a short
 * stage name ("register", "align", "photometric", "seams", "blend", "write").
 * Return non-zero to cancel; os_stitch then returns OS_ERR_CANCELLED.
 * Called from the stitching thread or from the core's worker threads (one call
 * at a time, never concurrently): a JNI binding must attach the calling thread.
 */
typedef int (*os_progress_cb)(void* user, double fraction, const char* stage);

/**
 * Stitches the session in session_dir (which holds session.json) into an
 * equirectangular JPEG with GPano XMP and EXIF at output_path.
 *
 * If report_json is non-NULL a JSON report is written into it (truncated to
 * report_capacity - 1 bytes, always NUL-terminated): per-frame residuals,
 * flags for frames that should be retaken, recovered intrinsics, timings.
 * Returns OS_OK or a negative OS_ERR_* code; on error the report holds
 * {"error": "..."}.
 */
int os_stitch(const char* session_dir, const char* output_path,
              const os_stitch_options* opts, os_progress_cb progress, void* user,
              char* report_json, int report_capacity);

/**
 * Prepares one captured frame for stitching while the capture goes on: detects
 * its registration features and caches them next to the frame as
 * <frame_path>.feat. width/height are the frame's upright size (session.json
 * camera.image_width/height); opts may be NULL (defaults). os_stitch then reads
 * the cache instead of detecting, so the preview appears sooner. Safe to call
 * from a background thread. opts->num_threads > 0 caps the threads it uses
 * (the setting is process-wide while the call runs). Returns OS_OK or OS_ERR_IO.
 */
int os_prepare_frame(const char* frame_path, int width, int height, const os_stitch_options* opts);

/**
 * Registers a captured frame b against an earlier frame a (both prepared with
 * os_prepare_frame, or prepared on the fly) and returns b's orientation as the
 * images see it, given a's. This lets the app measure the IMU's drift while the
 * capture goes on.
 *
 * q_a:     world_from_device of frame a (w x y z), trusted.
 * q_b_in:  the IMU's (drift-corrected) world_from_device for frame b: the prediction.
 * width/height/focal_px: the session camera (upright frame size, focal in pixels).
 * window_deg: how far the prediction may be off (search radius; e.g. 10).
 * q_b_out: b's world_from_device consistent with a and the images.
 * Returns the number of inlier matches (0 when the frames could not be
 * registered) or a negative OS_ERR_* code.
 */
int os_register_pair(const char* frame_a, const double q_a[4], const char* frame_b, const double q_b_in[4],
                     int width, int height, double focal_px, double window_deg, double q_b_out[4]);

typedef struct {
  double q_b[4];          /* b's world_from_device consistent with a and the images (when inliers > 0) */
  int inliers;            /* matches the rotation explains; 0 = not registered */
  int matches;            /* candidate matches near the prediction */
  /* Parallax: how far near things moved against far ones between the shots
     (90th percentile of the matches showing it, degrees), measured even when
     the rotation alone could not register the pair; 0 = none seen. */
  double parallax_deg;
  int parallax_matches;   /* matches that moved along one baseline */
} os_registration;

/**
 * os_register_pair, and what the matches say about parallax: a lens that moved
 * between the shots (the phone swung about the body, not turned about itself).
 * Returns the inlier count like os_register_pair; out is filled either way.
 */
int os_register_pair_ex(const char* frame_a, const double q_a[4], const char* frame_b, const double q_b_in[4],
                        int width, int height, double focal_px, double window_deg, os_registration* out);

/**
 * How far the camera's focal length is from what it reports, from two pictures
 * and how the phone turned between them: scale * focal_px fits the pictures.
 * gray_*: upright 8-bit images, row by row, a few hundred pixels wide; q_*:
 * world_from_device (w x y z); focal_px: the reported one, in their pixels.
 * Turns of 8 to 30 degrees work best. One pair can be 10 % off, and a lens
 * swung sideways along with the turn reads long by its path over the distance:
 * take the median of several pairs.
 * Returns the matches that agree on *scale (0.6 to 1.9); 0 = could not tell.
 */
int os_measure_focal(const uint8_t* gray_a, const double q_a[4], const uint8_t* gray_b, const double q_b[4],
                     int width, int height, double focal_px, double* scale);

/* ------------------------------------------------------------------------ */
/* Simulated camera (desktop tests, emulator / simulator demo mode)          */
/* ------------------------------------------------------------------------ */

typedef struct os_sim os_sim;

typedef struct {
  int width, height;      /* upright portrait image size of a captured frame */
  double hfov_deg;        /* horizontal FOV of that image */
  double vignetting;      /* strength a in V(r) = 1 + a r^2 (+ a/2 r^4), r = 1 at the corner; e.g. -0.3 */
  double noise_sigma;     /* additive Gaussian noise in 8-bit units */
  int jpeg_quality;
} os_sim_options;

/** Opens an equirectangular image as the scene. NULL on failure. */
os_sim* os_sim_open(const char* equirect_path, const os_sim_options* opts);
void os_sim_close(os_sim* sim);

/**
 * Renders the view for orientation q (world_from_device, w x y z) into an RGBA
 * buffer of width x height (any size; e.g. a small live preview). exposure is
 * a linear gain (1 = as recorded). Returns OS_OK.
 */
int os_sim_render_rgba(os_sim* sim, const double q[4], double exposure,
                       int width, int height, uint8_t* rgba_out);

/** Captures a full-size frame (opts width x height) to a JPEG file. */
int os_sim_capture_jpeg(os_sim* sim, const double q[4], double exposure,
                        const char* jpeg_path);

/* ------------------------------------------------------------------------ */
/* Viewer support                                                            */
/* ------------------------------------------------------------------------ */

/**
 * Converts an equirectangular JPEG into six cube faces of face_size pixels,
 * written as <out_prefix>{px,nx,py,ny,pz,nz}.jpg. Faces are in the
 * panorama's frame: +X/-X/+Y/-Y horizontal, +Z up, image centre = +Y.
 * Face orientation follows docs/SESSION-FORMAT.md ("Cube faces").
 */
int os_equirect_to_cube(const char* equirect_path, int face_size, const char* out_prefix);

#ifdef __cplusplus
}
#endif

#endif /* OPENNODAL_H */
