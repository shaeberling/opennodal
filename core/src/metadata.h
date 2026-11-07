// Photo Sphere (GPano) XMP and EXIF, spliced into a JPEG as APP1 segments.
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace os {

struct PanoMetadata {
  int fullWidth = 0, fullHeight = 0;
  int croppedWidth = 0, croppedHeight = 0, croppedLeft = 0, croppedTop = 0;
  bool hasHeading = false;
  double poseHeadingDeg = 0;
  std::string software;            // StitchingSoftware, EXIF Software: what stitched it
  std::string captureSoftware;     // CaptureSoftware: what took the photos (empty = software)
  int sourcePhotos = 0;
  std::string firstPhotoDate, lastPhotoDate;  // ISO 8601
  bool exposureLockUsed = false;
  // EXIF
  std::string make, model, dateTimeOriginal;  // "YYYY:MM:DD HH:MM:SS"
  bool hasGps = false;
  double lat = 0, lon = 0, alt = 0;
};

std::string buildGPanoXmp(const PanoMetadata& m);
std::vector<uint8_t> buildExif(const PanoMetadata& m);

// Inserts EXIF and XMP APP1 segments after SOI (and APP0, if present).
// Returns false if `jpeg` is not a JPEG or a segment would exceed 64 KB.
bool insertJpegMetadata(std::vector<uint8_t>& jpeg, const std::vector<uint8_t>& exif, const std::string& xmp);

// Reads the GPano crop (FullPano*, CroppedArea*) from a JPEG's XMP into m.
// Both XMP spellings are accepted: elements (<GPano:X>n</GPano:X>, as we
// write) and attributes (GPano:X="n", as cameras and Google's tools write).
// Returns false if any of the six is missing or not positive where it must be.
bool readGPanoCrop(const std::vector<uint8_t>& jpeg, PanoMetadata& m);

// "2026-11-05T23:50:04Z" -> "2026:11:05 23:50:04"; empty if unparseable.
std::string isoToExifDate(const std::string& iso);

}  // namespace os
