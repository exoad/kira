#pragma once
#include "kira/core.hxx"

namespace kira {
template<class A, class B, class C, class D, class E, class F, class G, class H>
struct T8
{
    A first;
    B second;
    C third;
    D fourth;
    E fifth;
    F sixth;
    G seventh;
    H eighth;
    bool operator==(const T8&) const = default;
};
template<class A, class B, class C, class D, class E, class F, class G, class H, class I>
struct T9
{
    A first;
    B second;
    C third;
    D fourth;
    E fifth;
    F sixth;
    G seventh;
    H eighth;
    I ninth;
    bool operator==(const T9&) const = default;
};
template<class A, class B, class C, class D, class E, class F, class G, class H, class I, class J>
struct T10
{
    A first;
    B second;
    C third;
    D fourth;
    E fifth;
    F sixth;
    G seventh;
    H eighth;
    I ninth;
    J tenth;
    bool operator==(const T10&) const = default;
};
template<class A, class B, class C, class D, class E, class F, class G, class H, class I, class J, class P11>
struct T11
{
    A first;
    B second;
    C third;
    D fourth;
    E fifth;
    F sixth;
    G seventh;
    H eighth;
    I ninth;
    J tenth;
    P11 item11;
    bool operator==(const T11&) const = default;
};
}
