#include <filesystem>
#include <fstream>
#include <opencv2/imgcodecs.hpp>

#include "cube.h"
#include "metadata.h"
#include "opensphere/opensphere.h"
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

TEST(gpano_crop_reads_back_in_both_xmp_spellings) {
  cv::Mat img(30, 40, CV_8UC3, cv::Scalar(90, 90, 90));
  std::vector<uint8_t> jpeg;
  cv::imencode(".jpg", img, jpeg);
  PanoMetadata m;
  m.fullWidth = 8192;
  m.fullHeight = 4096;
  m.croppedWidth = 4856;
  m.croppedHeight = 2180;
  m.croppedLeft = 1428;
  m.croppedTop = 1376;
  std::vector<uint8_t> ours = jpeg;
  CHECK(insertJpegMetadata(ours, {}, buildGPanoXmp(m)));
  PanoMetadata r;
  CHECK(readGPanoCrop(ours, r));
  CHECK(r.fullWidth == 8192 && r.fullHeight == 4096 && r.croppedWidth == 4856 && r.croppedHeight == 2180 &&
        r.croppedLeft == 1428 && r.croppedTop == 1376);

  // Attribute form, as cameras write it.
  std::string attr =
      "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">"
      "<rdf:Description rdf:about=\"\" xmlns:GPano=\"http://ns.google.com/photos/1.0/panorama/\" "
      "GPano:ProjectionType=\"equirectangular\" GPano:CroppedAreaImageWidthPixels=\"6000\" "
      "GPano:CroppedAreaImageHeightPixels = '1500' GPano:FullPanoWidthPixels=\"6000\" "
      "GPano:FullPanoHeightPixels=\"3000\" GPano:CroppedAreaLeftPixels=\"0\" GPano:CroppedAreaTopPixels=\"700\"/>"
      "</rdf:RDF></x:xmpmeta>";
  std::vector<uint8_t> cam = jpeg;
  CHECK(insertJpegMetadata(cam, {}, attr));
  PanoMetadata a;
  CHECK(readGPanoCrop(cam, a));
  CHECK(a.fullWidth == 6000 && a.fullHeight == 3000 && a.croppedWidth == 6000 && a.croppedHeight == 1500 &&
        a.croppedLeft == 0 && a.croppedTop == 700);

  PanoMetadata none;
  CHECK(!readGPanoCrop(jpeg, none));
}

// A partial sphere (GPano crop) must land where its crop says on the cube, not
// be stretched over the whole sphere (seen on a Pixel: a 213 x 96 deg capture
// filled the viewer up to the zenith and down to the nadir).
TEST(cube_faces_place_a_cropped_panorama) {
  const int W = 512, H = 256, N = 96;
  cv::Mat full(H, W, CV_8UC3);
  for (int y = 0; y < H; ++y)
    for (int x = 0; x < W; ++x)
      full.at<cv::Vec3b>(y, x) = cv::Vec3b((uint8_t)(40 + 200 * x / W), (uint8_t)(40 + 200 * y / H),
                                           (uint8_t)(140 + 80 * std::sin(x / 9.0) * std::cos(y / 7.0)));
  // Rows 80..199 (about +33 to -50 deg), columns 100..399 (about 211 deg).
  const int left = 100, top = 80, cw = 300, ch = 120;
  const std::string dir = std::filesystem::temp_directory_path().string() + "/opensphere_test_cube";
  std::filesystem::create_directories(dir);
  auto write = [&](const cv::Mat& img, const PanoMetadata* m, const std::string& path) {
    std::vector<uint8_t> jpeg;
    cv::imencode(".jpg", img, jpeg, {cv::IMWRITE_JPEG_QUALITY, 98});
    if (m) CHECK(insertJpegMetadata(jpeg, {}, buildGPanoXmp(*m)));
    std::ofstream(path, std::ios::binary).write((const char*)jpeg.data(), (std::streamsize)jpeg.size());
  };
  PanoMetadata m;
  m.fullWidth = W;
  m.fullHeight = H;
  m.croppedWidth = cw;
  m.croppedHeight = ch;
  m.croppedLeft = left;
  m.croppedTop = top;
  write(full, nullptr, dir + "/full.jpg");
  write(full(cv::Rect(left, top, cw, ch)).clone(), &m, dir + "/crop.jpg");
  CHECK(os_equirect_to_cube((dir + "/full.jpg").c_str(), N, (dir + "/full_").c_str()) == OS_OK);
  CHECK(os_equirect_to_cube((dir + "/crop.jpg").c_str(), N, (dir + "/crop_").c_str()) == OS_OK);

  int inside = 0, outside = 0, badInside = 0, badOutside = 0;
  double up = 0;
  for (int f = 0; f < 6; ++f) {
    cv::Mat a = cv::imread(dir + "/full_" + kCubeFaceNames[f] + ".jpg");
    cv::Mat b = cv::imread(dir + "/crop_" + kCubeFaceNames[f] + ".jpg");
    CHECK(a.rows == N && b.rows == N);
    if (a.rows != N || b.rows != N) return;
    CHECK(cv::mean(a)[0] > 30);  // the uncropped sphere fills every face
    if (f == 4) up = cv::mean(b)[0] + cv::mean(b)[1] + cv::mean(b)[2];
    for (int j = 0; j < N; ++j)
      for (int i = 0; i < N; ++i) {
        double yaw, pitch;
        yawPitchFromDir(cubeFaceDir(f, 2 * (i + 0.5) / N - 1, 2 * (j + 0.5) / N - 1), yaw, pitch);
        double x = (yaw + kPi) / (2 * kPi) * W - 0.5, y = (kPi / 2 - pitch) / kPi * H - 0.5;
        cv::Vec3b pa = a.at<cv::Vec3b>(j, i), pb = b.at<cv::Vec3b>(j, i);
        const double margin = 3;
        if (x > left + margin && x < left + cw - 1 - margin && y > top + margin && y < top + ch - 1 - margin) {
          ++inside;
          int d = std::abs(pa[0] - pb[0]) + std::abs(pa[1] - pb[1]) + std::abs(pa[2] - pb[2]);
          if (d > 24) ++badInside;
        } else if (x < left - margin || x > left + cw - 1 + margin || y < top - margin || y > top + ch - 1 + margin) {
          ++outside;
          if (pb[0] + pb[1] + pb[2] > 30) ++badOutside;
        }
      }
  }
  std::fprintf(stderr, "  inside %d (%d differ), outside %d (%d not black), up face sum of means %.2f\n", inside,
               badInside, outside, badOutside, up);
  CHECK(inside > 5000 && outside > 20000);
  CHECK(badInside <= inside / 200);
  CHECK(badOutside <= outside / 500);
  CHECK(up < 3);  // nothing above +33 deg was captured
}

