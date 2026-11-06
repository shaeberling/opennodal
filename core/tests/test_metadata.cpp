#include <opencv2/imgcodecs.hpp>

#include "metadata.h"
#include "test.h"

using namespace os;

TEST(xmp_has_gpano_fields) {
  PanoMetadata m;
  m.fullWidth = 8192;
  m.fullHeight = 4096;
  m.croppedWidth = 8192;
  m.croppedHeight = 3000;
  m.croppedTop = 500;
  m.hasHeading = true;
  m.poseHeadingDeg = -10;
  m.software = "OpenSphere 0.1.0";
  std::string x = buildGPanoXmp(m);
  CHECK(x.find("<GPano:ProjectionType>equirectangular</GPano:ProjectionType>") != std::string::npos);
  CHECK(x.find("<GPano:CroppedAreaTopPixels>500</GPano:CroppedAreaTopPixels>") != std::string::npos);
  CHECK(x.find("<GPano:PoseHeadingDegrees>350.0</GPano:PoseHeadingDegrees>") != std::string::npos);
  CHECK(x.find("http://ns.google.com/photos/1.0/panorama/") != std::string::npos);
  CHECK(x.size() < 4000);
}

TEST(jpeg_metadata_insertion_keeps_image_decodable) {
  cv::Mat img(64, 128, CV_8UC3, cv::Scalar(10, 200, 30));
  std::vector<uint8_t> jpeg;
  cv::imencode(".jpg", img, jpeg);
  PanoMetadata m;
  m.fullWidth = 128;
  m.fullHeight = 64;
  m.croppedWidth = 128;
  m.croppedHeight = 64;
  m.make = "Test";
  m.model = "Phone";
  m.dateTimeOriginal = "2026:11:05 12:00:00";
  m.hasGps = true;
  m.lat = 47.3769;
  m.lon = -8.5417;
  m.alt = 408;
  auto exif = buildExif(m);
  CHECK(exif.size() > 20 && exif[0] == 'E' && exif[6] == 'I' && exif[7] == 'I');
  CHECK(insertJpegMetadata(jpeg, exif, buildGPanoXmp(m)));
  cv::Mat back = cv::imdecode(jpeg, cv::IMREAD_COLOR);
  CHECK(back.size() == img.size());
  // The XMP APP1 segment is present with its namespace header.
  std::string bytes(jpeg.begin(), jpeg.end());
  CHECK(bytes.find("http://ns.adobe.com/xap/1.0/") != std::string::npos);
  CHECK(bytes.find("Exif") != std::string::npos);
}

TEST(heading_just_below_zero_is_written_as_zero) {
  PanoMetadata m;
  m.hasHeading = true;
  m.poseHeadingDeg = -0.02;
  CHECK(buildGPanoXmp(m).find("<GPano:PoseHeadingDegrees>0.0</GPano:PoseHeadingDegrees>") != std::string::npos);
  m.poseHeadingDeg = 359.96;
  CHECK(buildGPanoXmp(m).find("<GPano:PoseHeadingDegrees>0.0</GPano:PoseHeadingDegrees>") != std::string::npos);
}

TEST(iso_to_exif_date) {
  CHECK(isoToExifDate("2026-11-05T23:50:04Z") == "2026:11:05 23:50:04");
  CHECK(isoToExifDate("garbage").empty());
}
