package com.giga.aabridge.aa;

import android.content.Intent;

import androidx.car.app.CarAppService;
import androidx.car.app.Screen;
import androidx.car.app.Session;
import androidx.car.app.validation.HostValidator;

import com.giga.aabridge.core.BridgeLog;

/**
 * AA 侧入口。NAVIGATION 类目的模板是唯一能拿到宿主 Surface 的模板。
 *
 * <p>这里不引用任何高德的东西；要投谁由 TargetCatalog 在运行时决定。
 */
public final class BridgeCarAppService extends CarAppService {

    @Override
    public HostValidator createHostValidator() {
        // 侧载场景下 AA 客户端靠 Unknown sources 放行；宿主白名单不再二次收紧。
        return HostValidator.ALLOW_ALL_HOSTS_VALIDATOR;
    }

    @Override
    public Session onCreateSession() {
        BridgeLog.i("CarAppService 绑定，创建 Session");
        return new Session() {
            @Override
            public Screen onCreateScreen(Intent intent) {
                return new BridgeScreen(getCarContext());
            }
        };
    }
}
