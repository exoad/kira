#pragma once
#include "kira/core.hxx"

namespace kira {
template<class A, class B, class C, class D, class E, class F, class G>
struct T7
{
    A first;
    B second;
    C third;
    D fourth;
    E fifth;
    F sixth;
    G seventh;
    bool operator==(const T7&) const = default;
};
}
