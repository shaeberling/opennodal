#include <cstring>

#include "test.h"

std::vector<TestCase>& testRegistry() {
  static std::vector<TestCase> r;
  return r;
}
int g_failures = 0;

int main(int argc, char** argv) {
  int ran = 0;
  for (auto& t : testRegistry()) {
    if (argc > 1 && !std::strstr(t.name, argv[1])) continue;
    int before = g_failures;
    std::fprintf(stderr, "[ RUN  ] %s\n", t.name);
    t.fn();
    std::fprintf(stderr, "[ %s ] %s\n", g_failures == before ? " OK " : "FAIL", t.name);
    ++ran;
  }
  std::fprintf(stderr, "%d tests, %d failures\n", ran, g_failures);
  return g_failures ? 1 : 0;
}
