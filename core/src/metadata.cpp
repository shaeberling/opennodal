#include "metadata.h"

#include <cctype>
#include <cmath>
#include <cstdlib>
#include <cstdio>
#include <cstring>
#include <algorithm>

namespace os {

static std::string xmlEscape(const std::string& s) {
  std::string o;
  for (char c : s) {
    switch (c) {
      case '&': o += "&amp;"; break;
      case '<': o += "&lt;"; break;
      case '>': o += "&gt;"; break;
      case '"': o += "&quot;"; break;
      default: o += c;
    }
  }
  return o;
}

std::string buildGPanoXmp(const PanoMetadata& m) {
  std::string s;
  char buf[256];
  s += "<?xpacket begin=\"\xEF\xBB\xBF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n";
  s += "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"OpenSphere\">\n";
  s += " <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n";
  s += "  <rdf:Description rdf:about=\"\"\n";
  s += "    xmlns:GPano=\"http://ns.google.com/photos/1.0/panorama/\">\n";
  auto tag = [&](const char* name, const std::string& v) {
    s += "   <GPano:";
    s += name;
    s += ">" + xmlEscape(v) + "</GPano:";
    s += name;
    s += ">\n";
  };
  auto itag = [&](const char* name, int v) {
    std::snprintf(buf, sizeof buf, "%d", v);
    tag(name, buf);
  };
  auto dtag = [&](const char* name, double v) {
    std::snprintf(buf, sizeof buf, "%.1f", v);
    tag(name, buf);
  };
  tag("ProjectionType", "equirectangular");
  tag("UsePanoramaViewer", "True");
  if (!m.captureSoftware.empty() || !m.software.empty())
    tag("CaptureSoftware", m.captureSoftware.empty() ? m.software : m.captureSoftware);
  if (!m.software.empty()) tag("StitchingSoftware", m.software);
  itag("CroppedAreaImageWidthPixels", m.croppedWidth);
  itag("CroppedAreaImageHeightPixels", m.croppedHeight);
  itag("FullPanoWidthPixels", m.fullWidth);
  itag("FullPanoHeightPixels", m.fullHeight);
  itag("CroppedAreaLeftPixels", m.croppedLeft);
  itag("CroppedAreaTopPixels", m.croppedTop);
  if (m.hasHeading) {
    // Normalise after rounding to the written precision, so -0.02 becomes 0.0, not 360.0.
    double h = std::round(std::fmod(std::fmod(m.poseHeadingDeg, 360.0) + 360.0, 360.0) * 10) / 10;
    if (h >= 360.0) h -= 360.0;
    dtag("PoseHeadingDegrees", h);
  }
  dtag("PosePitchDegrees", 0.0);
  dtag("PoseRollDegrees", 0.0);
  if (m.sourcePhotos > 0) itag("SourcePhotosCount", m.sourcePhotos);
  if (!m.firstPhotoDate.empty()) tag("FirstPhotoDate", m.firstPhotoDate);
  if (!m.lastPhotoDate.empty()) tag("LastPhotoDate", m.lastPhotoDate);
  tag("ExposureLockUsed", m.exposureLockUsed ? "True" : "False");
  s += "  </rdf:Description>\n </rdf:RDF>\n</x:xmpmeta>\n";
  s += "<?xpacket end=\"w\"?>";
  return s;
}

namespace {
// Little-endian TIFF/EXIF writer: just the tags we use.
struct Ifd {
  struct Entry {
    uint16_t tag, type;
    uint32_t count;
    std::vector<uint8_t> data;  // value bytes (inline if <= 4)
    int pointerTo = -1;         // index of a child IFD whose offset is the value
  };
  std::vector<Entry> entries;
  void ascii(uint16_t tag, const std::string& v) {
    Entry e{tag, 2, (uint32_t)v.size() + 1, {}};
    e.data.assign(v.begin(), v.end());
    e.data.push_back(0);
    entries.push_back(e);
  }
  void shortv(uint16_t tag, uint16_t v) { entries.push_back({tag, 3, 1, {(uint8_t)(v & 255), (uint8_t)(v >> 8)}}); }
  void longv(uint16_t tag, uint32_t v) {
    entries.push_back({tag, 4, 1, {(uint8_t)v, (uint8_t)(v >> 8), (uint8_t)(v >> 16), (uint8_t)(v >> 24)}});
  }
  void bytes(uint16_t tag, uint16_t type, std::vector<uint8_t> v) {
    entries.push_back({tag, type, (uint32_t)v.size(), v});
  }
  void rationals(uint16_t tag, const std::vector<std::pair<uint32_t, uint32_t>>& r) {
    Entry e{tag, 5, (uint32_t)r.size(), {}};
    for (auto [n, d] : r) {
      for (int k = 0; k < 4; ++k) e.data.push_back((uint8_t)(n >> (8 * k)));
      for (int k = 0; k < 4; ++k) e.data.push_back((uint8_t)(d >> (8 * k)));
    }
    entries.push_back(e);
  }
  void pointer(uint16_t tag, int child) {
    Entry e{tag, 4, 1, {0, 0, 0, 0}};
    e.pointerTo = child;
    entries.push_back(e);
  }
  size_t size() const {
    size_t n = 2 + 12 * entries.size() + 4;
    for (auto& e : entries)
      if (e.data.size() > 4) n += (e.data.size() + 1) & ~size_t(1);
    return n;
  }
};

void put16(std::vector<uint8_t>& o, size_t at, uint16_t v) {
  o[at] = v & 255;
  o[at + 1] = v >> 8;
}
void put32(std::vector<uint8_t>& o, size_t at, uint32_t v) {
  for (int k = 0; k < 4; ++k) o[at + k] = (uint8_t)(v >> (8 * k));
}

std::vector<std::pair<uint32_t, uint32_t>> dms(double deg) {
  deg = std::abs(deg);
  uint32_t d = (uint32_t)deg;
  double mf = (deg - d) * 60;
  uint32_t m = (uint32_t)mf;
  uint32_t s100 = (uint32_t)std::lround((mf - m) * 60 * 100);
  return {{d, 1}, {m, 1}, {s100, 100}};
}
}  // namespace

std::vector<uint8_t> buildExif(const PanoMetadata& m) {
  std::vector<Ifd> ifds(1);
  Ifd& ifd0 = ifds[0];
  if (!m.make.empty()) ifd0.ascii(0x010F, m.make);
  if (!m.model.empty()) ifd0.ascii(0x0110, m.model);
  ifd0.shortv(0x0112, 1);
  ifd0.rationals(0x011A, {{72, 1}});
  ifd0.rationals(0x011B, {{72, 1}});
  ifd0.shortv(0x0128, 2);
  if (!m.software.empty()) ifd0.ascii(0x0131, m.software);
  ifd0.shortv(0x0213, 1);
  if (!m.dateTimeOriginal.empty()) ifd0.ascii(0x0132, m.dateTimeOriginal);
  ifds.push_back(Ifd());  // 1: Exif IFD
  ifds[0].pointer(0x8769, 1);
  ifds[1].bytes(0x9000, 7, {'0', '2', '3', '2'});
  if (!m.dateTimeOriginal.empty()) {
    ifds[1].ascii(0x9003, m.dateTimeOriginal);
    ifds[1].ascii(0x9004, m.dateTimeOriginal);
  }
  ifds[1].bytes(0x9101, 7, {1, 2, 3, 0});
  ifds[1].bytes(0xA000, 7, {'0', '1', '0', '0'});
  ifds[1].shortv(0xA001, 1);
  ifds[1].longv(0xA002, (uint32_t)m.croppedWidth);
  ifds[1].longv(0xA003, (uint32_t)m.croppedHeight);
  if (m.hasGps) {
    ifds.push_back(Ifd());  // 2: GPS IFD
    ifds[0].pointer(0x8825, 2);
    Ifd& g = ifds[2];
    g.bytes(0x0000, 1, {2, 3, 0, 0});
    g.ascii(0x0001, m.lat >= 0 ? "N" : "S");
    g.rationals(0x0002, dms(m.lat));
    g.ascii(0x0003, m.lon >= 0 ? "E" : "W");
    g.rationals(0x0004, dms(m.lon));
    g.bytes(0x0005, 1, {(uint8_t)(m.alt < 0 ? 1 : 0)});
    g.rationals(0x0006, {{(uint32_t)std::lround(std::abs(m.alt) * 100), 100}});
  }
  // Tags must be sorted within each IFD.
  for (auto& ifd : ifds)
    std::sort(ifd.entries.begin(), ifd.entries.end(), [](auto& a, auto& b) { return a.tag < b.tag; });
  // Layout: "Exif\0\0" + TIFF header (8) + IFDs back to back.
  std::vector<size_t> offs(ifds.size());
  size_t at = 8;
  for (size_t k = 0; k < ifds.size(); ++k) {
    offs[k] = at;
    at += ifds[k].size();
  }
  std::vector<uint8_t> t(at, 0);
  t[0] = 'I'; t[1] = 'I'; put16(t, 2, 42); put32(t, 4, 8);
  for (size_t k = 0; k < ifds.size(); ++k) {
    const Ifd& ifd = ifds[k];
    size_t p = offs[k];
    size_t extra = p + 2 + 12 * ifd.entries.size() + 4;
    put16(t, p, (uint16_t)ifd.entries.size());
    p += 2;
    for (const auto& e : ifd.entries) {
      put16(t, p, e.tag);
      put16(t, p + 2, e.type);
      put32(t, p + 4, e.count);
      if (e.pointerTo >= 0) {
        put32(t, p + 8, (uint32_t)offs[e.pointerTo]);
      } else if (e.data.size() <= 4) {
        for (size_t b = 0; b < e.data.size(); ++b) t[p + 8 + b] = e.data[b];
      } else {
        put32(t, p + 8, (uint32_t)extra);
        std::memcpy(&t[extra], e.data.data(), e.data.size());
        extra += (e.data.size() + 1) & ~size_t(1);
      }
      p += 12;
    }
    put32(t, p, 0);  // no next IFD
  }
  std::vector<uint8_t> out = {'E', 'x', 'i', 'f', 0, 0};
  out.insert(out.end(), t.begin(), t.end());
  return out;
}

bool insertJpegMetadata(std::vector<uint8_t>& jpeg, const std::vector<uint8_t>& exif, const std::string& xmp) {
  if (jpeg.size() < 4 || jpeg[0] != 0xFF || jpeg[1] != 0xD8) return false;
  static const char kXmpNs[] = "http://ns.adobe.com/xap/1.0/";
  std::vector<uint8_t> segs;
  auto seg = [&](const std::vector<uint8_t>& payload) {
    size_t len = payload.size() + 2;
    if (len > 0xFFFF) return false;
    segs.push_back(0xFF);
    segs.push_back(0xE1);
    segs.push_back((uint8_t)(len >> 8));
    segs.push_back((uint8_t)(len & 255));
    segs.insert(segs.end(), payload.begin(), payload.end());
    return true;
  };
  if (!exif.empty() && !seg(exif)) return false;
  if (!xmp.empty()) {
    std::vector<uint8_t> p(kXmpNs, kXmpNs + sizeof(kXmpNs));  // includes the NUL
    p.insert(p.end(), xmp.begin(), xmp.end());
    if (!seg(p)) return false;
  }
  size_t pos = 2;
  if (jpeg.size() > 6 && jpeg[2] == 0xFF && jpeg[3] == 0xE0) pos = 4 + ((jpeg[4] << 8) | jpeg[5]);
  jpeg.insert(jpeg.begin() + pos, segs.begin(), segs.end());
  return true;
}

std::string isoToExifDate(const std::string& iso) {
  int Y, M, D, h, m, s;
  if (std::sscanf(iso.c_str(), "%d-%d-%dT%d:%d:%d", &Y, &M, &D, &h, &m, &s) != 6) return "";
  char buf[32];
  std::snprintf(buf, sizeof buf, "%04d:%02d:%02d %02d:%02d:%02d", Y, M, D, h, m, s);
  return buf;
}

bool readGPanoCrop(const std::vector<uint8_t>& jpeg, PanoMetadata& m) {
  if (jpeg.size() < 4 || jpeg[0] != 0xFF || jpeg[1] != 0xD8) return false;
  static const char kXmpNs[] = "http://ns.adobe.com/xap/1.0/";
  const size_t nsLen = sizeof kXmpNs;  // includes the NUL that ends the namespace
  std::string xmp;
  // Walk the marker segments up to the scan; collect every XMP APP1.
  size_t p = 2;
  while (p + 4 <= jpeg.size() && jpeg[p] == 0xFF) {
    uint8_t marker = jpeg[p + 1];
    if (marker == 0xFF) { ++p; continue; }  // fill byte
    if (marker == 0xD8 || (marker >= 0xD0 && marker <= 0xD7) || marker == 0x01) { p += 2; continue; }
    if (marker == 0xDA || marker == 0xD9) break;  // start of scan / end of image
    size_t len = (size_t)jpeg[p + 2] << 8 | jpeg[p + 3];
    if (len < 2 || p + 2 + len > jpeg.size()) break;
    const uint8_t* body = jpeg.data() + p + 4;
    size_t bodyLen = len - 2;
    if (marker == 0xE1 && bodyLen > nsLen && std::memcmp(body, kXmpNs, nsLen) == 0)
      xmp.append((const char*)body + nsLen, bodyLen - nsLen);
    p += 2 + len;
  }
  if (xmp.empty()) return false;
  auto read = [&](const char* name, int& out) {
    const std::string key = std::string("GPano:") + name;
    for (size_t at = xmp.find(key); at != std::string::npos; at = xmp.find(key, at + 1)) {
      size_t q = at + key.size();
      // A longer tag that starts with this name is not this tag.
      if (q < xmp.size() && (std::isalnum((unsigned char)xmp[q]) || xmp[q] == '_')) continue;
      while (q < xmp.size() && std::isspace((unsigned char)xmp[q])) ++q;
      if (q >= xmp.size()) return false;
      if (xmp[q] == '=') {  // attribute: GPano:X="n"
        ++q;
        while (q < xmp.size() && std::isspace((unsigned char)xmp[q])) ++q;
        if (q >= xmp.size() || (xmp[q] != '"' && xmp[q] != '\'')) continue;
        ++q;
      } else if (xmp[q] == '>') {  // element: <GPano:X>n</GPano:X>
        ++q;
      } else {
        continue;
      }
      while (q < xmp.size() && std::isspace((unsigned char)xmp[q])) ++q;
      char* end = nullptr;
      long v = std::strtol(xmp.c_str() + q, &end, 10);
      if (end == xmp.c_str() + q) continue;
      out = (int)v;
      return true;
    }
    return false;
  };
  PanoMetadata r;
  if (!read("FullPanoWidthPixels", r.fullWidth) || !read("FullPanoHeightPixels", r.fullHeight) ||
      !read("CroppedAreaImageWidthPixels", r.croppedWidth) || !read("CroppedAreaImageHeightPixels", r.croppedHeight) ||
      !read("CroppedAreaLeftPixels", r.croppedLeft) || !read("CroppedAreaTopPixels", r.croppedTop))
    return false;
  if (r.fullWidth <= 0 || r.fullHeight <= 0 || r.croppedWidth <= 0 || r.croppedHeight <= 0 || r.croppedTop < 0 ||
      r.croppedLeft < 0)
    return false;
  m.fullWidth = r.fullWidth;
  m.fullHeight = r.fullHeight;
  m.croppedWidth = r.croppedWidth;
  m.croppedHeight = r.croppedHeight;
  m.croppedLeft = r.croppedLeft;
  m.croppedTop = r.croppedTop;
  return true;
}

}  // namespace os
