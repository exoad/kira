// withvalue: `with` on a value type runs. A struct copy edits only the copy; a class clone
// copies the fields, the block edits them, and `initially` runs again on the copy, so the
// receiver the caller holds never changes.
#include "../expected/src/lang/withvalue.kira.hxx"

#include <cstdio>
#include <memory>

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
    std::printf("withvalue - with on a value type copies it\n\n");

    const withvalue::Pt p{1, 2};
    const auto q = withvalue::shift(p);
    check(p.x == 1 && p.y == 2, "the struct receiver is unchanged");
    check(q.x == 11 && q.y == 4, "the block edited the struct copy");

    const auto base = std::make_shared<withvalue::Cfg>(1, 0);
    check(base->n == 1 && base->seen == 10, "a class construction ran initially");

    const auto copy = withvalue::bump(base, 2);
    check(copy != base, "a class with copy is a new object");
    check(base->n == 1 && base->seen == 10, "the class receiver is unchanged");
    check(copy->n == 3, "the block edited the class copy");
    check(copy->seen == 30, "initially ran again on the copy after the block");

    const auto child = std::make_shared<withvalue::Child>(1, 0, 0);
    check(child->n == 1 && child->seen == 10 && child->extra == 2, "a subclass construction ran both initializers");
    const auto childCopy = withvalue::bumpChild(child, 2);
    check(childCopy != child && child->n == 1 && child->seen == 10 && child->extra == 2, "the subclass receiver is unchanged");
    check(childCopy->n == 3 && childCopy->seen == 30 && childCopy->extra == 4, "the copy re-ran the base and the subclass initializers");

    const auto seeded = withvalue::makeSeed(1);
    check(seeded.n == 2, "a struct construction ran initially");
    const auto reseeded = withvalue::seed(seeded);
    check(seeded.n == 2, "the struct receiver is unchanged");
    check(reseeded.n == 13, "the struct copy re-ran initially after the block");
    check(withvalue::EMPTY.n == 1, "an empty struct construction ran initially");
    check(withvalue::makeHolder().s.n == 5, "a struct field default ran the nested initially");

    const auto box = withvalue::makeBox(4);
    check(box.value == 4 && box.seen == 1, "a generic struct construction ran initially");
    const auto boxCopy = withvalue::touchBox(box);
    check(box.value == 4 && box.seen == 1, "the generic struct receiver is unchanged");
    check(boxCopy.value == 5 && boxCopy.seen == 2, "the generic struct copy re-ran initially");

    std::printf("\n%d checks, %d failed\n", checks, failures);
    return failures == 0 ? 0 : 1;
}
