package com.acme.contract;

/** A library interface that writes down a method every Java object has, as java.util.Comparator does with equals. */
public interface Named {
    String label();

    @Override
    String toString();
}
