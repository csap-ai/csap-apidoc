package ai.csap.apidoc.boot.autoconfigure.hiddene2e;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import ai.csap.apidoc.annotation.Api;
import ai.csap.apidoc.annotation.ApiOperation;
import ai.csap.apidoc.boot.autoconfigure.dbe2e.DbE2eResp;

/**
 * 公开的类,带两个隐藏接口:注解隐藏和 hiddenMethod。
 */
@RestController
@Api(value = "open", description = "公开", hiddenMethod = "byList")
@RequestMapping("/open")
public class OpenController {

    @PostMapping("/visible")
    @ApiOperation(value = "公开接口", description = "公开接口")
    public DbE2eResp visible(@RequestBody HiddenReq req) {
        return reply(req);
    }

    @PostMapping("/secret-annotation")
    @ApiOperation(value = "注解隐藏", description = "注解隐藏", hidden = true, group = "secretGroup")
    public DbE2eResp byAnnotation(@RequestBody HiddenReq req) {
        return reply(req);
    }

    @PostMapping("/secret-list")
    @ApiOperation(value = "列表隐藏", description = "列表隐藏")
    public DbE2eResp byList(@RequestBody HiddenReq req) {
        return reply(req);
    }

    static DbE2eResp reply(HiddenReq req) {
        DbE2eResp resp = new DbE2eResp();
        resp.setId(1L);
        resp.setName(req.getName());
        return resp;
    }
}
