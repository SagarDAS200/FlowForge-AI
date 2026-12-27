package com.flowforge;
import org.springframework.http.HttpStatus;
public class ApiException extends RuntimeException {
    final HttpStatus status;
    public ApiException(HttpStatus status,String message){super(message);this.status=status;}
    static ApiException bad(String m){return new ApiException(HttpStatus.BAD_REQUEST,m);}
    static ApiException missing(){return new ApiException(HttpStatus.NOT_FOUND,"Resource not found");}
    static ApiException conflict(String m){return new ApiException(HttpStatus.CONFLICT,m);}
}
