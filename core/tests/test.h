// A very small test harness: TEST(name) { CHECK(cond); }
#pragma once

#include <cmath>
#include <cstdio>
#include <functional>
#include <string>
#include <vector>

struct TestCase {
  const char* name;
  std::function<void()> fn;
};
std::vector<TestCase>& testRegistry();
extern int g_failures;

struct TestRegistrar {
  TestRegistrar(const char* n, std::function<void()> f) { testRegistry().push_back({n, std::move(f)}); }
};

#define TEST(name)                                          \
  static void test_##name();                                \
  static TestRegistrar reg_##name(#name, test_##name);      \
  static void test_##name()

#define CHECK(cond)                                                              \
  do {                                                                           \
    if (!(cond)) {                                                               \
      std::fprintf(stderr, "  FAILED %s:%d: %s\n", __FILE__, __LINE__, #cond);   \
      ++g_failures;                                                              \
    }                                                                            \
  } while (0)

#define CHECK_NEAR(a, b, tol)                                                                  \
  do {                                                                                         \
    double _a = (a), _b = (b);                                                                 \
    if (!(std::abs(_a - _b) <= (tol))) {                                                       \
      std::fprintf(stderr, "  FAILED %s:%d: %s = %g, expected %g ± %g\n", __FILE__, __LINE__, \
                   #a, _a, _b, (double)(tol));                                                \
      ++g_failures;                                                                            \
    }                                                                                          \
  } while (0)
