package com.adventuregame.exception;

/** The model answered, but not with usable story content. Safe to retry. */
public final class StoryFormatException extends RuntimeException {
    public StoryFormatException(String message) { super(message); }
    public StoryFormatException(String message, Throwable cause) { super(message, cause); }
}
