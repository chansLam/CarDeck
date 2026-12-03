package com.android.systemui;

import android.service.dreams.DreamService;

/**
 * Factory screensaver service: hosts {@link DessertCaseView} inside a rescaling container and
 * starts the juggle once dreaming begins.
 */
public class DessertCaseDream extends DreamService {
    private DessertCaseView mView;
    private DessertCaseView.RescalingContainer mContainer;

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        setInteractive(false);
        mView = new DessertCaseView(this);
        mContainer = new DessertCaseView.RescalingContainer(this);
        mContainer.setView(mView);
        setContentView(mContainer);
    }

    @Override
    public void onDreamingStarted() {
        super.onDreamingStarted();
        mView.postDelayed(new Runnable() {
            @Override
            public void run() {
                mView.start();
            }
        }, 1000L);
    }

    @Override
    public void onDreamingStopped() {
        mView.stop();
        super.onDreamingStopped();
    }
}
