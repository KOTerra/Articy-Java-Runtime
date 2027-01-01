package com.articy.runtime.model;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.LocalizationManager;

/**
 * Represents a single line of dialogue or a choice.
 */
public class DialogueFragment extends PausableNode {
    private long speakerId;
    private String menuText;
    private String stageDirections;

    public long getSpeakerId() {
        return speakerId;
    }

    public void setSpeakerId(long speakerId) {
        this.speakerId = speakerId;
    }

    @Override
    public String getText() {
        return super.getText();
    }

    public String getTextKey() {
        return getRawText();
    }

    @Override
    public void setText(String raw) {
        super.setText(raw);
    }

    /** Returns the voice-over asset id for this fragment's text key in the current language, or null. */
    public String getTextVoAsset() {
        LocalizationManager loc = getLocalization();
        String raw = getRawText();
        return (loc != null && raw != null) ? loc.getVoAsset(raw) : null;
    }

    public String getMenuText() {
        return loc(menuText);
    }

    public String getMenuTextKey() {
        return menuText;
    }

    public void setMenuText(String raw) {
        this.menuText = raw;
    }

    public String getStageDirections() {
        return loc(stageDirections);
    }

    public String getStageDirectionsKey() {
        return stageDirections;
    }

    public void setStageDirections(String raw) {
        this.stageDirections = raw;
    }

    @Override
    protected Object getUniversalProperty(String name) {
        if ("MenuText".equals(name)) return menuText;
        if ("StageDirections".equals(name)) return stageDirections;
        if ("Speaker".equals(name)) return speakerId;
        return super.getUniversalProperty(name);
    }

    @Override
    protected boolean setUniversalProperty(String name, Object value) {
        if ("MenuText".equals(name)) {
            menuText = value != null ? String.valueOf(value) : null;
            return true;
        }
        if ("StageDirections".equals(name)) {
            stageDirections = value != null ? String.valueOf(value) : null;
            return true;
        }
        if ("Speaker".equals(name)) {
            if (value == null) {
                speakerId = 0L;
                return true;
            }
            if (value instanceof Number) {
                speakerId = ((Number) value).longValue();
                return true;
            }
            if (value instanceof ArticyObject) {
                speakerId = ((ArticyObject) value).getId();
                return true;
            }
            if (value instanceof String) {
                try {
                    speakerId = ArticyDatabase.parseHexId((String) value);
                    return true;
                } catch (NumberFormatException e) {
                    return false;
                }
            }
            return false;
        }
        return super.setUniversalProperty(name, value);
    }
}
