package com.haodaone.attendance.dto;

public class AttendanceCheckInRequest {
    private Double latitude;
    private Double longitude;
    private Double accuracy;
    private Long timestamp;
    private String source;
    private String deviceId;
    private Long officeLocationId;
    private Boolean wfh;
    private String workingMode;
    /**
     * Optional check-in selfie as base64 (raw or a "data:image/jpeg;base64,..." URL).
     * JPEG/PNG only, at most 1 MB decoded. Required when the company policy demands a selfie.
     */
    private String selfieImage;

    public String getSelfieImage() {
        return selfieImage;
    }

    public void setSelfieImage(String selfieImage) {
        this.selfieImage = selfieImage;
    }

    public Double getLatitude() {
        return latitude;
    }

    public void setLatitude(Double latitude) {
        this.latitude = latitude;
    }

    public Double getLongitude() {
        return longitude;
    }

    public void setLongitude(Double longitude) {
        this.longitude = longitude;
    }

    public Double getAccuracy() {
        return accuracy;
    }

    public void setAccuracy(Double accuracy) {
        this.accuracy = accuracy;
    }

    public Long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(Long timestamp) {
        this.timestamp = timestamp;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public String getDeviceId() {
        return deviceId;
    }

    public void setDeviceId(String deviceId) {
        this.deviceId = deviceId;
    }

    public Long getOfficeLocationId() {
        return officeLocationId;
    }

    public void setOfficeLocationId(Long officeLocationId) {
        this.officeLocationId = officeLocationId;
    }

    public Boolean getWfh() {
        return wfh;
    }

    public void setWfh(Boolean wfh) {
        this.wfh = wfh;
    }

    public String getWorkingMode() {
        return workingMode;
    }

    public void setWorkingMode(String workingMode) {
        this.workingMode = workingMode;
    }

    /** Verified check-in (V72): the id from /api/attendance/passkeys/check-in/options and the phone's signed answer. */
    private String passkeyRequestId;
    private String passkeyResponse;

    public String getPasskeyRequestId() { return passkeyRequestId; }
    public void setPasskeyRequestId(String passkeyRequestId) { this.passkeyRequestId = passkeyRequestId; }
    public String getPasskeyResponse() { return passkeyResponse; }
    public void setPasskeyResponse(String passkeyResponse) { this.passkeyResponse = passkeyResponse; }
}
