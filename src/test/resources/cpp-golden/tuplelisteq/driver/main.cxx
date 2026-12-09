// tuplelisteq: List.contains compares generated tuple values structurally.
#include "../expected/src/lang/tuplelisteq.kira.hxx"

#include <cstdio>

namespace
{
    int checks = 0;
    int failures = 0;

    void check(bool ok, const char* what)
    {
        ++checks;
        if(ok)
        {
            std::printf("  ok    %s\n", what);
        }
        else
        {
            std::printf("  FAIL  %s\n", what);
            ++failures;
        }
    }
}

int main()
{
    std::printf("tuplelisteq - List.contains compares generated tuples by value\n\n");

    check(tuplelisteq::eightContains(), "contains finds an equal T8 with the same nested struct");
    check(!tuplelisteq::eightContainsDiff(), "contains misses a T8 with a different nested struct");
    check(tuplelisteq::elevenContains(), "contains finds an equal T11");
    check(!tuplelisteq::elevenContainsDiff(), "contains misses a T11 with a different scalar");

    std::printf("\n%d checks, %d failed\n", checks, failures);
    return failures == 0 ? 0 : 1;
}
