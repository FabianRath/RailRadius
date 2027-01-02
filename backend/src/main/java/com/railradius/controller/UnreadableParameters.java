package com.railradius.controller;

import java.io.IOException;

import jakarta.servlet.http.HttpServletResponse;
import org.apache.tomcat.util.http.InvalidParameterException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;

/**
 * Answers a request whose parameters Tomcat refuses to read, such as bytes that are no character in UTF-8 (400) or a
 * form that is too large (413). Without it the request counts as a failure of the app.
 */
@ControllerAdvice
public class UnreadableParameters {

    @ExceptionHandler(InvalidParameterException.class)
    void refuse(InvalidParameterException refusal, HttpServletResponse response) throws IOException {
        response.sendError(refusal.getErrorCode());
    }
}
