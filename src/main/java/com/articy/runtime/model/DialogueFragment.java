package com.articy.runtime.model;

/**
 * Represents a single line of dialogue or a choice.
 */
public class DialogueFragment extends PausableNode {
    private long speakerId;
    private String text;
    private String menuText;
    private String stageDirections;

    public long getSpeakerId() {
        return speakerId;
    }

    public void setSpeakerId(long speakerId) {
        this.speakerId = speakerId;
    }

    public String getText() {
        return loc(text);
    }

    public String getTextKey() {
        return text;
    }

    public void setText(String raw) {
        this.text = raw;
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
        if ("Text".equals(name)) return text;
        if ("MenuText".equals(name)) return menuText;
        if ("StageDirections".equals(name)) return stageDirections;
        if ("Speaker".equals(name)) return speakerId;
        return super.getUniversalProperty(name);
    }

    @Override
    protected boolean setUniversalProperty(String name, Object value) {
        if ("Text".equals(name)) {
            text = value != null ? String.valueOf(value) : null;
            return true;
        }
        if ("MenuText".equals(name)) {
            menuText = value != null ? String.valueOf(value) : null;
            return true;
        }
        if ("StageDirections".equals(name)) {
            stageDirections = value != null ? String.valueOf(value) : null;
            return true;
        }
        return super.setUniversalProperty(name, value);
    }
}
