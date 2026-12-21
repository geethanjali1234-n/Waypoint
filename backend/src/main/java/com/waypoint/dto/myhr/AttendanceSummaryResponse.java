package com.waypoint.dto.myhr;
public record AttendanceSummaryResponse(long peopleCurrentlyInOffice,long totalTapIns,long missingTapOuts,double averageCompletedDurationMinutes) { }
