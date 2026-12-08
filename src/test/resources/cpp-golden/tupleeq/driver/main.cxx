// tupleeq: nested tuples compare by value, including a user struct's field.
#include "../expected/src/lang/tupleeq.kira.hxx"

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
    std::printf("tupleeq - nested tuples compare by value, including struct elements\n\n");

    check(tupleeq::same(), "nested tuples with the same values are equal");
    check(!tupleeq::notSame(), "the same tuples are not unequal");
    check(!tupleeq::scalarDiff(), "a different inner integer breaks equality");
    check(!tupleeq::pointDiff(), "a different struct field breaks equality");
    check(!tupleeq::textDiff(), "a different string field breaks equality");
    check(tupleeq::deeperSame(), "three-deep tuples with the same values are equal");
    check(!tupleeq::deeperDiff(), "a different Bool inside the third element breaks equality");

    std::printf("\n%d checks, %d failed\n", checks, failures);
    return failures == 0 ? 0 : 1;
}
