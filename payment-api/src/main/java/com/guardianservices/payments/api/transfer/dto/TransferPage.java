package com.guardianservices.payments.api.transfer.dto;

import java.util.List;

public record TransferPage(List<TransferResponse> items, int page, int size) {
}
