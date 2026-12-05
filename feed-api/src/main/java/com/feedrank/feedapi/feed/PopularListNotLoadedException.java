package com.feedrank.feedapi.feed;

public class PopularListNotLoadedException extends RuntimeException {

    public PopularListNotLoadedException() {
        super("No active popular list; run offline/build_popular.py and offline/import_popular.py");
    }
}
