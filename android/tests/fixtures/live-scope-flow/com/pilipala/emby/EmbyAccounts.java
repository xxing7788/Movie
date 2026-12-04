package com.pilipala.emby;
public final class EmbyAccounts {public static Object lastContext;public static EmbyLibrary open(Object context,String key){lastContext=context;return new EmbyLibrary();}}
