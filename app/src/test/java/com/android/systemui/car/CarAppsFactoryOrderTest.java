package com.android.systemui.car;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/** Default desktop ordering must match the factory desktop (AppsConfig.mClassicConfigAppMap). */
public class CarAppsFactoryOrderTest {

    @Test
    public void factoryOrderMatchesClassicLaunchMap() {
        assertEquals(Arrays.asList(
                CarPackages.NAVI_TENCENT,
                CarPackages.MUSIC_WT,
                CarPackages.RADIO_TENCENT,
                CarPackages.ERYANET_LINK,
                CarPackages.AIR_CONDITIONER,
                CarPackages.NAVI_AMAP,
                CarPackages.PHONE,
                CarPackages.CAR_DVR,
                CarPackages.VEHICLE_SETTING,
                CarPackages.SYSTEM_SETTING,
                CarPackages.COMFORT_COCKPIT,
                CarPackages.SOFT_MANAGER,
                CarPackages.FILE_MANAGER,
                CarPackages.CALL_CENTER,
                CarPackages.SPEECH), CarApps.FACTORY_ORDER);
    }

    @Test
    public void factoryRankPutsKnownPackagesFirstAndUnknownLast() {
        assertEquals(0, CarApps.factoryRank(CarPackages.NAVI_TENCENT));
        assertEquals(7, CarApps.factoryRank(CarPackages.CAR_DVR));
        assertEquals(14, CarApps.factoryRank(CarPackages.SPEECH));
        assertEquals(Integer.MAX_VALUE, CarApps.factoryRank("com.example.unknown"));
        assertEquals(Integer.MAX_VALUE, CarApps.factoryRank(null));
    }

    @Test
    public void stableSortKeepsUnknownAppsInTheirIncomingOrderAtTheEnd() {
        List<CarApp> apps = new ArrayList<CarApp>(Arrays.asList(
                tile("zzz", "Zzz"),
                tile(CarPackages.FILE_MANAGER, "文件管理"),
                tile(CarPackages.NAVI_TENCENT, "腾讯地图"),
                tile("aaa", "Aaa"),
                tile(CarPackages.CAR_DVR, "环视记录仪")));

        CarApps.sortByFactoryOrder(apps);

        assertEquals(Arrays.asList(
                CarPackages.NAVI_TENCENT, CarPackages.CAR_DVR, CarPackages.FILE_MANAGER,
                "zzz", "aaa"),
                pkgs(apps));
    }

    private static CarApp tile(String pkg, String label) {
        return new CarApp("installed:" + pkg, label, pkg, null, 0, null);
    }

    private static List<String> pkgs(List<CarApp> apps) {
        List<String> out = new ArrayList<String>(apps.size());
        for (CarApp app : apps) {
            out.add(app.pkg);
        }
        return out;
    }
}
