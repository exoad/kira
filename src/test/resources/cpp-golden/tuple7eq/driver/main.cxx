// tuple7eq: a generated T7 compares its nested T2, Pair and T3 elements by value.
#include "../expected/src/lang/tuple7eq.kira.hxx"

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
    std::printf("tuple7eq - generated T7 tuples compare nested elements by value\n\n");

    check(tuple7eq::same(), "generated T7 tuples with the same values are equal");
    check(!tuple7eq::notSame(), "the same T7 tuples are not unequal");
    check(!tuple7eq::scalarDiff(), "a different inner T2 integer breaks equality");
    check(!tuple7eq::pointDiff(), "a different Pair struct field breaks equality");
    check(!tuple7eq::textDiff(), "a different Pair string breaks equality");
    check(!tuple7eq::thirdDiff(), "a different T3 element breaks equality");

    std::printf("\n%d checks, %d failed\n", checks, failures);
    return failures == 0 ? 0 : 1;
}
