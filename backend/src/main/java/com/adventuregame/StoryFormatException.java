package com.adventuregame;

/** The model answered, but not with usable story content. Safe to retry. */
final class StoryFormatException extends RuntimeException {
    StoryFormatException(String message) { super(message); }
    StoryFormatException(String message, Throwable cause) { super(message, cause); }
}
