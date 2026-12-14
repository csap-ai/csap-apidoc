package ai.csap.apidoc.boot.autoconfigure.hiddene2e;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import ai.csap.apidoc.annotation.Api;
import ai.csap.apidoc.annotation.ApiOperation;
import ai.csap.apidoc.boot.autoconfigure.dbe2e.DbE2eResp;

/**
 * 整个隐藏的类。
 */
@RestController
@Api(value = "secret", description = "隐藏的类", hidden = true)
@RequestMapping("/secret-class")
public class SecretController {

    @PostMapping("/call")
    @ApiOperation(value = "隐藏类接口", description = "隐藏类接口")
    public DbE2eResp call(@RequestBody HiddenReq req) {
        return OpenController.reply(req);
    }
}
