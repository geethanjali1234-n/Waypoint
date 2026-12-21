package com.waypoint.dto.myhr;
import java.util.List;
public record AttendanceSessionPageResponse(List<AttendanceSessionResponse> items,long total,int page,int size) { }
