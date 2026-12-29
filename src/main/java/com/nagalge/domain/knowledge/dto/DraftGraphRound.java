package com.nagalge.domain.knowledge.dto;

import com.nagalge.domain.document.service.DraftJobWorker.DraftInput;
import com.nagalge.domain.knowledge.service.GraphDraftUpdateService.LatestConfirmation;

import java.util.List;

/** JOB-05가 같은 회차에 그래프에 반영하고 JOB-06에 넘길 입력. */
public record DraftGraphRound(
        List<LatestConfirmation> confirmations,
        DraftInput draft
) {
    public DraftGraphRound {
        confirmations = List.copyOf(confirmations);
        draft = new DraftInput(List.copyOf(draft.questions()), List.copyOf(draft.confirmedValues()));
    }
}
