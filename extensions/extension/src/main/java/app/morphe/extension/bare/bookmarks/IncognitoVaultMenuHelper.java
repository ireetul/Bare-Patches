package app.morphe.extension.bare.bookmarks;

import android.view.Menu;
import android.view.MenuItem;
import android.view.SubMenu;

@SuppressWarnings("unused")
public final class IncognitoVaultMenuHelper {
    public static final int MENU_ID_IMPORT_FROM_NORMAL = 0x70010001;
    private static final String IMPORT_FROM_NORMAL_TITLE = "Import from normal mode";

    private IncognitoVaultMenuHelper() {
    }

    /**
     * Injects "Import from normal mode" into the same menu/submenu and group as
     * Chromium's Import HTML item (resolved dynamically at patch time).
     */
    public static void injectImportFromNormal(Menu rootMenu, int importMenuItemId) {
        if (rootMenu == null || importMenuItemId == 0) {
            return;
        }
        if (rootMenu.findItem(MENU_ID_IMPORT_FROM_NORMAL) != null) {
            return;
        }

        Menu targetMenu = findContainingMenu(rootMenu, importMenuItemId);
        if (targetMenu == null) {
            return;
        }

        MenuItem importItem = targetMenu.findItem(importMenuItemId);
        int groupId = importItem != null ? importItem.getGroupId() : Menu.NONE;
        int order = importItem != null ? importItem.getOrder() : Menu.NONE;

        MenuItem added = targetMenu.add(
                groupId,
                MENU_ID_IMPORT_FROM_NORMAL,
                order,
                IMPORT_FROM_NORMAL_TITLE
        );
        if (added != null) {
            added.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
            added.setVisible(true);
            added.setEnabled(true);
        }
    }

    private static Menu findContainingMenu(Menu menu, int targetItemId) {
        int size = menu.size();
        for (int i = 0; i < size; i++) {
            MenuItem item = menu.getItem(i);
            if (item == null) {
                continue;
            }
            if (item.getItemId() == targetItemId) {
                return menu;
            }
            if (item.hasSubMenu()) {
                SubMenu subMenu = item.getSubMenu();
                if (subMenu != null) {
                    Menu nested = findContainingMenu(subMenu, targetItemId);
                    if (nested != null) {
                        return nested;
                    }
                }
            }
        }
        return null;
    }
}
