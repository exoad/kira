// tuple8to11: generated tuples of arity 8 through 11 compare their nested elements by value.
#include "../expected/src/lang/tuple8to11.kira.hxx"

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
    std::printf("tuple8to11 - generated T8 through T11 tuples compare nested elements by value\n\n");

    check(tuple8to11::eightSame(), "T8 tuples with the same values are equal");
    check(!tuple8to11::eightDiff(), "a different T8 scalar breaks equality");
    check(tuple8to11::nineSame(), "T9 tuples with the same values are equal");
    check(!tuple8to11::nineDiff(), "a different T9 scalar breaks equality");
    check(tuple8to11::tenSame(), "T10 tuples with the same values are equal");
    check(!tuple8to11::tenDiff(), "a different T10 scalar breaks equality");
    check(tuple8to11::elevenSame(), "T11 tuples with the same values are equal");
    check(!tuple8to11::elevenDiff(), "a different T11 scalar breaks equality");

    std::printf("\n%d checks, %d failed\n", checks, failures);
    return failures == 0 ? 0 : 1;
}
